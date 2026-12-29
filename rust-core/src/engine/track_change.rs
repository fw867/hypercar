//! Associate player callbacks with a dispatched skip before publishing a PCM cut.
//! The timeout limits correlation only. There is no timed mute or extra PCM buffer.
use super::SourceEvent;
use crate::aux_audio::{CutKind, Input, TrackStop};
use std::collections::VecDeque;
use std::time::{Duration, Instant};

pub(super) const SKIP_TTL: Duration = Duration::from_secs(1);
const STOP_FOLLOW_UP: Duration = Duration::from_millis(600);

#[derive(Default)]
pub(super) struct TrackChanges {
    // Player notifications and key receipts originate on different threads.
    last: Option<Instant>,
    // A PLAYING notification can overtake a key receipt without being a cut.
    last_transition: Option<Instant>,
    last_skip: Option<Instant>,
    player: Option<i64>,
    skip: Option<Skip>,
    // A restart can win the race with the successful Binder/socket receipt.
    // Retain its predecessor to reject receipts from an earlier transition.
    unpaired_boundary: Option<(Option<Instant>, Confirmation, bool)>,
}

struct Skip {
    sent: Instant,
    // A real pause still retires everything before it. A later track
    // confirmation must neither admit those samples nor drop resumed music.
    since: Instant,
    first: Option<Confirmation>,
    callbacks: VecDeque<Expected>,
}

struct Expected {
    since: Instant,
    restart: bool,
    metadata: bool,
}

struct Confirmation {
    at: Instant,
    generation: u64,
}

impl Skip {
    fn new(sent: Instant, previous: Option<Self>) -> Self {
        let mut callbacks = previous.map_or_else(VecDeque::new, |skip| skip.callbacks);
        // Keep the receipts for overlapping presses, not an unbounded history.
        // Each can explain one restart and one metadata transition in either order.
        while callbacks.len() >= 8 { callbacks.pop_front(); }
        callbacks.push_back(Expected { since: sent, restart: true, metadata: true });
        Self { sent, since: sent, first: None, callbacks }
    }

    fn consume(&mut self, at: Instant, metadata: bool) -> bool {
        self.callbacks.retain(|entry| (entry.restart || entry.metadata) && at.duration_since(entry.since) < SKIP_TTL);
        self.callbacks.iter_mut().any(|entry| {
            let accepted = std::mem::take(if metadata { &mut entry.metadata } else { &mut entry.restart });
            // Whichever signal arrives first gives only its counterpart a
            // fresh window. Neither can renew itself or an unconfirmed key.
            if accepted { entry.since = at; }
            accepted
        })
    }
}

impl TrackChanges {
    pub(super) fn dispatch(&mut self, input: &Input, event: SourceEvent, now: Instant) -> Option<SourceEvent> {
        let (at, player) = match event {
            SourceEvent::TrackSkip { at } => {
                if now.saturating_duration_since(at) >= SKIP_TTL ||
                    self.last_skip.is_some_and(|last| at <= last) { return None; }
                self.last_skip = Some(at);
                if self.last_transition.is_some_and(|last| at <= last) {
                    // A real seek remains a seek unless the key was issued
                    // between the previous transition and this restart. Never
                    // replay the tail fade or move an already applied cutoff.
                    if let Some((_, restart, metadata)) = self.unpaired_boundary.take_if(|(before, restart, _)|
                        before.is_none_or(|previous| at > previous) && at <= restart.at) {
                        let mut skip = Skip::new(at, None);
                        skip.consume(restart.at, metadata);
                        skip.since = restart.at;
                        skip.first = Some(restart);
                        self.skip = Some(skip);
                    }
                    return None;
                }
                self.unpaired_boundary = None;
                self.skip = Some(Skip::new(at, self.skip.take()));
                return Some(event);
            }
            SourceEvent::PhoneMediaPlayback { at, player, .. } |
            SourceEvent::PhoneMediaBoundary { at, player, .. } => (at, player),
            _ => return None,
        };
        if self.last.is_some_and(|last| at < last) || self.player.is_some_and(|old| player < old) {
            return None;
        }
        self.last = Some(at);
        let changed_player = self.player.replace(player).is_some_and(|old| old != player);
        let previous = self.last_transition;
        if changed_player || !matches!(event, SourceEvent::PhoneMediaPlayback { playing: true, .. }) {
            self.last_transition = Some(at);
            self.unpaired_boundary = None;
        }
        // A callback sampled before the outstanding key cannot confirm it or
        // move its cutoff. It can still restore playback after a real pause.
        if self.skip.as_ref().is_some_and(|skip| at < skip.sent) {
            if let SourceEvent::PhoneMediaPlayback { playing, .. } = event {
                input.observe_phone_playback(playing, at);
                if !playing {
                    let generation = input.publish_cut(at, CutKind::Normal)?;
                    return Some(SourceEvent::MediaBoundary { generation, at });
                }
            }
            return None;
        }
        // consume() expires each expected callback independently. STOPPED
        // has its own window measured from confirmation, not key dispatch.
        if changed_player { self.skip = None; }
        let kind = match event {
            SourceEvent::PhoneMediaPlayback { playing, stopped, .. } => {
                // Repeated MEDIA_INIT can retire a wire flush without changing
                // the track. It must not turn the paired metadata into a new cut.
                if let Some(skip) = self.skip.as_ref().filter(|_| !playing && stopped) {
                    if let Some(first) = skip.first.as_ref().filter(|c| at.duration_since(c.at) < STOP_FOLLOW_UP) {
                        match input.stop_after_track(at, first.at, skip.since, first.generation) {
                            TrackStop::Published => return Some(SourceEvent::MediaBoundary { generation: first.generation, at }),
                            TrackStop::Repeated => return None,
                            TrackStop::Unpaired => {}
                        }
                    }
                }
                input.observe_phone_playback(playing, at);
                if playing { return None; }
                // PAUSED always gets a normal cut. STOPPED after a confirmed
                // skip still retires playback claims but shares the song edge.
                if let Some(skip) = self.skip.as_mut().filter(|s| s.first.is_none()) { skip.since = at; }
                CutKind::Normal
            }
            SourceEvent::PhoneMediaBoundary { track_changed, restart, .. } => {
                if let Some(skip) = self.skip.as_mut() {
                    if (track_changed || restart) && skip.consume(at, track_changed) {
                        // Several keys can be sent before any player callback.
                        // Once the newest edge is applied, callbacks for earlier
                        // keys must not advance the PCM cutoff into the new song.
                        if skip.first.is_some() { return None; }
                        let generation = input.publish_cut(at, CutKind::Track { since: skip.since })?;
                        skip.first = Some(Confirmation { at, generation });
                        return Some(SourceEvent::MediaBoundary { generation, at });
                    }
                }
                self.skip = None;
                if track_changed { CutKind::Track { since: at } } else { CutKind::Normal }
            }
            _ => return None,
        };
        let generation = input.publish_cut(at, kind)?;
        if let SourceEvent::PhoneMediaBoundary { track_changed, restart, .. } = event {
            if !changed_player && (track_changed || restart) {
                self.unpaired_boundary = Some((previous, Confirmation { at, generation }, track_changed));
            }
        }
        Some(SourceEvent::MediaBoundary { generation, at })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn signal(at: Instant, player: i64, track_changed: bool, restart: bool) -> SourceEvent {
        SourceEvent::PhoneMediaBoundary { at, player, track_changed, restart }
    }

    #[test]
    fn coalesces_one_restart_metadata_pair_but_never_two_skips_tracks_or_seeks() {
        let input = Input::default();
        let mut changes = TrackChanges::default();
        let start = Instant::now();
        let t = |ms| start + Duration::from_millis(ms);
        let mut notify = |at, event| changes.dispatch(&input, event, at);
        for offset in [0, 180] {
            let at = t(offset);
            assert!(notify(at, SourceEvent::TrackSkip { at }).is_some());
            let reset = t(offset + 30);
            assert!(notify(reset, signal(reset, 1, false, true)).is_some());
            let (cut, remote) = input.pending_media_cut(None).unwrap();
            assert!(remote);
            assert_eq!(cut.kind, CutKind::Track { since: at });
            let metadata = t(offset + 80);
            assert!(notify(metadata, signal(metadata, 1, true, false)).is_none());
            assert!(input.pending_media_cut(Some(reset)).is_none());
            assert!(input.boundary_guard(cut.generation).is_some());
        }
        for ms in [280, 300, 340, 370] {
            assert!(notify(t(ms), signal(t(ms), 1, ms <= 300, false)).is_some());
            assert_eq!(input.latest_media_boundary(), Some(t(ms)));
        }
    }

    #[test]
    fn playback_sampled_before_the_key_is_not_lost_or_paired_with_the_key() {
        let mut changes = TrackChanges::default();
        let input = Input::default();
        let start = Instant::now();
        let t = |ms| start + Duration::from_millis(ms);
        let playback = |ms, playing| SourceEvent::PhoneMediaPlayback {
            playing, stopped: false, player: 1, at: t(ms),
        };
        assert!(changes.dispatch(&input, playback(1, false), t(1)).is_some());
        assert!(input.playing_generation().is_none());
        let key = t(20);
        assert!(changes.dispatch(&input, SourceEvent::TrackSkip { at: key }, key).is_some());
        assert!(changes.dispatch(&input, playback(19, true), t(21)).is_none());
        assert!(input.playing_generation().is_some());
        assert!(changes.dispatch(&input, playback(18, false), t(22)).is_none());
        assert!(input.playing_generation().is_some());
        assert!(changes.dispatch(&input, signal(t(40), 1, true, false), t(40)).is_some());
        assert_eq!(input.pending_media_cut(None).unwrap().0.kind, CutKind::Track { since: key });
    }

    #[test]
    fn playing_between_dispatch_and_receipt_does_not_move_the_track_cut_to_the_title() {
        for title_first in [false, true] {
            let mut changes = TrackChanges::default();
            let input = Input::default();
            let key = Instant::now();
            let t = |ms| key + Duration::from_millis(ms);
            let playing = SourceEvent::PhoneMediaPlayback { playing: true, stopped: false, player: 1, at: t(5) };
            assert!(changes.dispatch(&input, playing, t(5)).is_none());
            if title_first {
                assert!(changes.dispatch(&input, signal(t(8), 1, true, false), t(8)).is_some());
            }
            let receipt = SourceEvent::TrackSkip { at: key };
            assert_eq!(changes.dispatch(&input, receipt, t(10)).is_some(), !title_first);
            assert_eq!(changes.dispatch(&input, signal(t(100), 1, false, true), t(100)).is_some(), !title_first);
            let expected = if title_first { t(8) } else { key };
            assert_eq!(input.pending_media_cut(None).unwrap().0.kind, CutKind::Track { since: expected });
        }
    }

    #[test]
    fn late_title_restart_and_repeated_stop_share_one_pending_flush_until_resume() {
        let mut changes = TrackChanges::default();
        let input = Input::default();
        let key = Instant::now();
        let t = |ms| key + Duration::from_millis(ms);
        changes.dispatch(&input, SourceEvent::TrackSkip { at: key }, key);
        assert!(changes.dispatch(&input, signal(t(950), 1, true, false), t(950)).is_some());
        let (track, _) = input.pending_media_cut(None).unwrap();
        assert!(changes.dispatch(&input, signal(t(1001), 1, false, true), t(1001)).is_none());
        let playback = |ms, playing| SourceEvent::PhoneMediaPlayback { at: t(ms), player: 1, playing, stopped: !playing };
        assert!(changes.dispatch(&input, playback(1010, false), t(1010)).is_some());
        assert!(changes.dispatch(&input, playback(1050, false), t(1050)).is_none());
        assert!(input.playing_generation().is_none());
        assert!(input.boundary_guard(track.generation).is_some());
        let (stop, remote) = input.pending_media_cut(Some(track.at)).unwrap();
        assert!(!remote);
        assert_eq!(stop.kind, CutKind::FollowupStop { track: track.at, since: key });
        assert!(input.pending_media_cut(None).unwrap().1);
        assert!(input.pending_media_cut(Some(t(1010))).is_none());
        changes.dispatch(&input, playback(1060, true), t(1060));
        assert!(input.boundary_guard(track.generation).is_none());
        assert!(changes.dispatch(&input, playback(1070, false), t(1070)).is_some());
        assert_eq!(input.pending_media_cut(Some(stop.at)).unwrap().0.kind, CutKind::Normal);
    }

    #[test]
    fn metadata_before_key_receipt_does_not_flush_the_followup_stop_twice() {
        let input = Input::default();
        let mut changes = TrackChanges::default();
        let key = Instant::now();
        let title = key + Duration::from_millis(5);
        assert!(changes.dispatch(&input, signal(title, 1, true, false), title).is_some());
        assert!(changes.dispatch(&input, SourceEvent::TrackSkip { at: key }, title).is_none());
        let stop = title + Duration::from_millis(599);
        assert!(changes.dispatch(&input, SourceEvent::PhoneMediaPlayback {
            playing: false, stopped: true, player: 1, at: stop,
        }, stop).is_some());
        let (cut, remote) = input.pending_media_cut(Some(title)).unwrap();
        assert!(!remote);
        assert_eq!(cut.kind, CutKind::FollowupStop { track: title, since: title });
        assert!(input.pending_media_cut(None).unwrap().1);
    }

    #[test]
    fn only_a_successful_key_between_the_last_transition_and_restart_can_claim_its_title() {
        for key_ms in [5, 20] {
            let input = Input::default();
            let mut changes = TrackChanges::default();
            let start = Instant::now();
            let t = |ms| start + Duration::from_millis(ms);
            changes.dispatch(&input, signal(t(10), 1, false, false), t(10));
            assert!(changes.dispatch(&input, signal(t(30), 1, false, true), t(30)).is_some());
            let receipt = SourceEvent::TrackSkip { at: t(key_ms) };
            assert!(changes.dispatch(&input, receipt, t(40)).is_none());
            assert_eq!(input.latest_media_boundary(), Some(t(30)));
            assert_eq!(changes.dispatch(&input, signal(t(500), 1, true, false), t(500)).is_some(), key_ms == 5);
            assert!(changes.dispatch(&input, signal(t(550), 1, true, false), t(550)).is_some());
        }
    }

    #[test]
    fn a_real_pause_during_dispatch_fences_old_pcm_without_losing_the_resumed_head() {
        let input = Input::default();
        let mut changes = TrackChanges::default();
        let at = Instant::now();
        changes.dispatch(&input, SourceEvent::TrackSkip { at }, at);
        let pause = at + Duration::from_millis(10);
        let event = SourceEvent::PhoneMediaPlayback { playing: false, stopped: false, player: 1, at: pause };
        assert!(changes.dispatch(&input, event, pause).is_some());
        let (cut, remote) = input.pending_media_cut(None).unwrap();
        assert_eq!(cut.kind, CutKind::Normal);
        assert!(remote);
        let resume = pause + Duration::from_millis(40);
        let event = SourceEvent::PhoneMediaPlayback { playing: true, stopped: false, player: 1, at: resume };
        assert!(changes.dispatch(&input, event, resume).is_none());
        let metadata = resume + Duration::from_millis(80);
        assert!(changes.dispatch(&input, signal(metadata, 1, true, false), metadata).is_some());
        assert_eq!(input.pending_media_cut(Some(pause)).unwrap().0.kind, CutKind::Track { since: pause });
    }

    #[test]
    fn repeated_init_invalidates_an_old_flush_but_not_the_restart_metadata_pair() {
        let input = Input::default();
        let mut changes = TrackChanges::default();
        let at = Instant::now() - Duration::from_millis(50);
        changes.dispatch(&input, SourceEvent::TrackSkip { at }, at);
        let reset = at + Duration::from_millis(20);
        assert!(changes.dispatch(&input, signal(reset, 1, false, true), reset).is_some());
        input.media_restart();
        let metadata = Instant::now();
        assert!(changes.dispatch(&input, signal(metadata, 1, true, false), metadata).is_none());
        let (cut, remote) = input.pending_media_cut(None).unwrap();
        assert_eq!(cut.kind, CutKind::Track { since: at });
        assert!(!remote);
        let stop = metadata + Duration::from_millis(1);
        let event = SourceEvent::PhoneMediaPlayback { playing: false, stopped: true, player: 1, at: stop };
        assert!(changes.dispatch(&input, event, stop).is_some());
        assert!(input.pending_media_cut(Some(reset)).unwrap().1);
    }

    #[test]
    fn overlapping_keys_share_only_the_latest_unapplied_audio_boundary() {
        for first_is_title in [false, true] {
            let input = Input::default();
            let mut changes = TrackChanges::default();
            let start = Instant::now();
            let t = |ms| start + Duration::from_millis(ms);
            for at in [start, t(50)] {
                assert!(changes.dispatch(&input, SourceEvent::TrackSkip { at }, at).is_some());
            }
            // B and C report progress and titles after both keys. Each has
            // a separate receipt, but the last dispatch already supersedes B.
            for (ms, title) in [(70, first_is_title), (90, !first_is_title),
                                (110, first_is_title), (880, !first_is_title)] {
                let event = signal(t(ms), 2, title, !title);
                assert_eq!(changes.dispatch(&input, event, t(ms)).is_some(), ms == 70);
            }
            let (cut, remote) = input.pending_media_cut(None).unwrap();
            assert!(remote);
            assert_eq!(cut.at, t(70));
            assert_eq!(cut.kind, CutKind::Track { since: t(50) });
            // There is no blanket debounce for another genuine song or seek.
            assert!(changes.dispatch(&input, signal(t(900), 2, true, false), t(900)).is_some());
            assert!(changes.dispatch(&input, signal(t(920), 2, false, false), t(920)).is_some());
        }
    }

    #[test]
    fn a_late_title_does_not_reflush_after_a_pause_and_immediate_resume() {
        let input = Input::default();
        let mut changes = TrackChanges::default();
        let start = Instant::now();
        let t = |ms| start + Duration::from_millis(ms);
        changes.dispatch(&input, SourceEvent::TrackSkip { at: start }, start);
        assert!(changes.dispatch(&input, signal(t(30), 1, false, true), t(30)).is_some());
        for (ms, playing) in [(60, false), (61, true)] {
            let event = SourceEvent::PhoneMediaPlayback { playing, stopped: false, player: 1, at: t(ms) };
            assert_eq!(changes.dispatch(&input, event, t(ms)).is_some(), !playing);
        }
        assert!(changes.dispatch(&input, signal(t(780), 1, true, false), t(780)).is_none());
        assert_eq!(input.latest_media_boundary(), Some(t(60)));
        assert!(changes.dispatch(&input, signal(t(900), 1, true, false), t(900)).is_some());
    }

    #[test]
    fn late_restart_proves_its_own_title_across_the_key_timeout() {
        let mut changes = TrackChanges::default();
        let input = Input::default();
        let key = Instant::now();
        let reset = key + Duration::from_millis(950);
        let title = key + Duration::from_millis(1200);
        changes.dispatch(&input, SourceEvent::TrackSkip { at: key }, key);
        assert!(changes.dispatch(&input, signal(reset, 3, false, true), reset).is_some());
        assert!(changes.dispatch(&input, signal(title, 3, true, false), title).is_none());
        assert_eq!(input.latest_media_boundary(), Some(reset));
    }

    #[test]
    fn stale_dispatch_new_player_and_timeout_cannot_coalesce_a_new_song() {
        for (next_player, gap) in [(2, 10), (1, 1000), (1, 1100)] {
            let input = Input::default();
            let mut changes = TrackChanges::default();
            let at = Instant::now();
            let reset = at + Duration::from_millis(20);
            let next = reset + Duration::from_millis(gap);
            assert!(changes.dispatch(&input, SourceEvent::TrackSkip { at }, at).is_some());
            assert!(changes.dispatch(&input, signal(reset, 1, false, true), reset).is_some());
            assert!(changes.dispatch(&input, signal(next, next_player, true, false), next).is_some());
            assert_eq!(input.pending_media_cut(None).unwrap().0.kind, CutKind::Track { since: next });
            assert!(changes.dispatch(&input, SourceEvent::TrackSkip { at }, next).is_none());
        }
        let input = Input::default();
        let mut changes = TrackChanges::default();
        let at = Instant::now();
        assert!(changes.dispatch(&input, SourceEvent::TrackSkip { at }, at + SKIP_TTL).is_none());
        assert!(input.latest_media_boundary().is_none());
    }

    #[test]
    fn stopped_after_confirmed_skip_keeps_local_cut_and_pause_always_flushes() {
        for (stopped, confirmed, remote) in [(true, true, false), (false, true, true), (true, false, true)] {
            let input = Input::default();
            let mut changes = TrackChanges::default();
            let at = Instant::now();
            changes.dispatch(&input, SourceEvent::TrackSkip { at }, at);
            let track = at + Duration::from_millis(50);
            if confirmed {
                assert!(changes.dispatch(&input, signal(track, 3, true, false), track).is_some());
            }
            let pause = track + Duration::from_millis(530);
            let event = SourceEvent::PhoneMediaPlayback { playing: false, stopped, player: 3, at: pause };
            assert!(changes.dispatch(&input, event, pause).is_some());
            // A slower mixer may not have processed the original track yet.
            assert!(input.pending_media_cut(None).unwrap().1);
            let (cut, flush) = input.pending_media_cut(Some(track)).unwrap();
            assert_eq!((cut.at, flush), (pause, remote));
            assert!(input.playing_generation().is_none());
            let resume = pause + Duration::from_millis(1);
            let event = SourceEvent::PhoneMediaPlayback { playing: true, stopped: false, player: 3, at: resume };
            assert!(changes.dispatch(&input, event, resume).is_none());
            assert!(input.playing_generation().is_some());
            let (late, flush) = input.pending_media_cut(Some(track)).unwrap();
            assert_eq!(late.generation, cut.generation);
            assert!(!flush);
        }
    }
}
