//! Controller-side resource arbitration, matching CatPlay's initial modes and request semantics.
use crate::bplist::{self, Value};
use std::time::{Duration, Instant};

const ANYTIME: i64 = 100;
const USER_INITIATED: i64 = 500;
const NEVER: i64 = 1000;

#[derive(Clone, Debug, PartialEq, Eq)]
enum BorrowId {
    Anonymous,
    // Inferred only from ccNC modesChanged. A formal Borrow supersedes this hint.
    Snapshot,
    Number(i64),
    Text(String),
    // Keep /info ownership intact on malformed input. Only a formal release can clear it.
    UnknownInitial,
}
impl BorrowId {
    fn parse(value: &Value) -> Option<Self> {
        match value.get("borrowID") {
            None => Some(Self::Anonymous),
            Some(Value::String(s)) if s.is_empty() => Some(Self::Anonymous),
            Some(Value::Int(n)) => Some(Self::Number(*n)),
            Some(Value::String(s)) if s.len() <= 256 => Some(Self::Text(s.clone())),
            _ => None, // A malformed release must never pop an anonymous borrow.
        }
    }
}

#[derive(Clone, Debug, Eq)]
struct Borrow {
    id: BorrowId,
    unborrow: i64,
    // The event and control readers may acquire the modes lock out of order.
    ccnc_received: Option<Instant>,
}

// Refreshing a hold's receive time is not a change of grant or constraints.
impl PartialEq for Borrow {
    fn eq(&self, other: &Self) -> bool {
        self.id == other.id && self.unborrow == other.unborrow
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct Resource {
    permanent: i64,
    current: i64,
    borrows: Vec<Borrow>,
    take: i64,
    borrow: i64,
}

// Track which resource fields came from /info. Two declarations can supply
// complementary constraints without letting a default overwrite an explicit one.
#[derive(Default)]
struct ResourceFields {
    current: bool, permanent: bool, take: bool, borrow: bool, unborrow: bool,
}
impl ResourceFields {
    fn merge_owner(&mut self, resource: &mut Resource, entry: &Value) -> Option<()> {
        let fields = entry.as_dict()?;
        for key in ["resourceID", "permanentEntity", "entity", "takeConstraint", "borrowConstraint"] {
            if fields.iter().filter(|(k, _)| k.as_str() == Some(key)).nth(1).is_some() { return None; }
        }
        let owner = integer(entry, "permanentEntity")?;
        if !(1..=2).contains(&owner) || self.permanent && resource.permanent != owner { return None; }
        resource.permanent = owner;
        resource.current = owner;
        self.current = true;
        self.permanent = true;
        for (key, seen, field) in [("takeConstraint", &mut self.take, &mut resource.take),
            ("borrowConstraint", &mut self.borrow, &mut resource.borrow)] {
            if entry.get(key).is_none() { continue; }
            let value = constraint(entry, key)?;
            if *seen && *field != value { return None; }
            *field = value;
            *seen = true;
        }
        Some(())
    }

    fn ownership(entry: &Value) -> Self {
        Self { current: true, permanent: true, take: entry.get("takeConstraint").is_some(),
            borrow: entry.get("borrowConstraint").is_some(), unborrow: false }
    }
    fn defaults(&self) -> String {
        let fields = [("current",self.current), ("permanent",self.permanent), ("take",self.take),
            ("borrow",self.borrow), ("unborrow",self.unborrow)];
        let names = fields.iter().filter_map(|(name, present)| (!present).then_some(*name)).collect::<Vec<_>>();
        if names.is_empty() { "none".into() } else { names.join(",") }
    }
}
impl Default for Resource {
    fn default() -> Self { Self::owned(1, ANYTIME, ANYTIME) }
}
impl Resource {
    fn owned(entity: i64, take: i64, borrow: i64) -> Self {
        Self { permanent: entity, current: entity, borrows: Vec::new(), take, borrow }
    }
    fn unborrow_constraint(&self) -> i64 {
        self.borrows.iter().map(|b| b.unborrow).max().unwrap_or(ANYTIME)
    }
    fn record_borrow(&mut self, id: BorrowId, unborrow: i64, ccnc_received: Option<Instant>) -> bool {
        // Preserve the single anonymous camera borrow on a receiver-owned screen.
        // Otherwise only named borrows are idempotent; anonymous borrows nest.
        if id != BorrowId::Anonymous || self.permanent == self.current {
            if let Some(existing) = self.borrows.iter_mut().find(|b| b.id == id) {
                // A retransmitted ID can tighten the constraint, never silently relax it.
                existing.unborrow = if id == BorrowId::Anonymous { unborrow } else { existing.unborrow.max(unborrow) };
                existing.ccnc_received = existing.ccnc_received.max(ccnc_received);
                return true;
            }
        }
        if self.borrows.len() >= 64 { return false; }
        self.borrows.push(Borrow { id, unborrow, ccnc_received });
        true
    }
    fn allowed(priority: i64, constraint: i64) -> bool {
        match constraint { ANYTIME => true, USER_INITIATED => priority == USER_INITIATED, _ => false }
    }
    fn take_by(&mut self, actor: i64, priority: i64, take: i64, borrow: i64) -> bool {
        let other = 3 - actor;
        if self.current == other && !Self::allowed(priority, self.unborrow_constraint()) { return false; }
        if self.permanent != actor && !Self::allowed(priority, self.take) { return false; }
        *self = Self::owned(actor, take, borrow);
        true
    }
    fn request(&mut self, value: &Value, actor: i64) -> bool {
        self.checked_request(value, actor, None).is_ok()
    }
    fn checked_request(&mut self, value: &Value, actor: i64, ccnc_received: Option<Instant>) -> Result<(), &'static str> {
        let other = 3 - actor;
        match integer(value, "transferType") {
            Some(1) => {
                let (Some(priority), Some(take), Some(borrow)) = (
                    priority(value), constraint(value, "takeConstraint"), constraint(value, "borrowConstraint"),
                ) else { return Err("take-fields"); };
                self.take_by(actor, priority, take, borrow).then_some(()).ok_or("take-or-unborrow-constraint")
            }
            Some(2) => {
                if !release_fields_empty(value) { return Err("release-fields"); }
                if self.permanent == actor { *self = Self::owned(0, ANYTIME, ANYTIME); }
                else if self.current == actor && self.permanent == other {
                    // Untake releases all temporary holds without changing the permanent grant.
                    self.borrows.clear();
                    self.current = self.permanent;
                }
                Ok(())
            }
            Some(3) => {
                if value.get("takeConstraint").is_some() || value.get("borrowConstraint").is_some() { return Err("borrow-fields"); }
                let (Some(priority), Some(unborrow)) = (priority(value), constraint(value, "unborrowConstraint")) else { return Err("borrow-priority-or-constraint"); };
                let Some(id) = BorrowId::parse(value) else { return Err("borrow-id"); };
                if self.permanent == actor {
                    if self.current != actor || resource_id(value) != Some(0) { return Err("borrow-owner"); }
                } else if self.current != actor {
                    if !Self::allowed(priority, self.borrow) { return Err("borrow-constraint"); }
                    self.permanent = other;
                    self.current = actor;
                }
                if self.snapshot_hold() { self.borrows.clear(); }
                self.record_borrow(id, unborrow, ccnc_received).then_some(()).ok_or("borrow-limit")
            }
            Some(4) => {
                if !release_fields_empty(value) { return Err("release-fields"); }
                let Some(id) = BorrowId::parse(value) else { return Err("borrow-id"); };
                if self.current == actor {
                    if let Some(index) = self.borrows.iter().rposition(|b| b.id == id ||
                        b.id == BorrowId::Snapshot && id == BorrowId::Anonymous) {
                        if let (Some(release), Some(start)) = (ccnc_received, self.borrows[index].ccnc_received) {
                            if release < start {
                                crate::emit_log("HYUNDAI-CCNC: ignored queued Unborrow predating active screen hold");
                                return Ok(());
                            }
                        }
                        self.borrows.remove(index);
                        if self.borrows.is_empty() { self.current = self.permanent; }
                    }
                } else if self.current == other && self.permanent == actor { return Err("unborrow-owner"); }
                Ok(())
            }
            _ => Err("transfer-type"),
        }
    }
    fn snapshot_hold(&self) -> bool {
        matches!(self.borrows.as_slice(), [Borrow { id: BorrowId::Snapshot, .. }])
    }
}

pub struct ModeReply {
    pub body: Vec<u8>,
    /// A committed permanent Take (true) or its release (false). Borrows are transient.
    pub receiver_audio_take: Option<bool>,
    pub audio_returned: bool,
    pub audio_requires_claim: bool,
}

// #320: a verified M2PRO asks for video without releasing its initial screen.
// This exception is local to type 110. Never publish it as a resource or HID grant.
#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
enum M2ProVideo {
    #[default]
    Disabled,
    PendingSetup,
    Waiting(std::time::Instant),
    Handoff(std::time::Instant),
    Streaming,
}

// Only an installed ccNC video stream can need a post-camera replacement.
#[derive(Clone, Copy, Debug, Default)]
enum CcncParking {
    #[default]
    NotInstalled,
    Idle,
    Borrowed,
    Returned(tokio::time::Instant),
}

// MGU-81 can report an empty borrowID in /info and return a named ID at reconnect.
// Never infer a release from requestUI alone or from an unmatched live camera return.
#[derive(Clone, Debug)]
enum InitialScreenReturn {
    Anonymous,
    AwaitingUi(BmwScreenReturn),
}

#[derive(Clone, Debug)]
struct BmwScreenReturn {
    since: Instant,
    // Remember previously returned IDs, including interleaved camera and parking
    // returns. A live borrow always gets normal ID matching before this dedup.
    returned: Vec<BorrowId>,
    // The event and control readers can deliver an old return after the same
    // ID has been borrowed again. Compare against that hold, not another overlay.
    held_since: Vec<(BorrowId, Instant)>,
    // Only a matched, protected borrow/return cycle can enable the late path.
    overlay_at: Option<Instant>,
}

const BMW_RETURN_PAIR: Duration = Duration::from_secs(1);
// #565: the named overlay lasted 32s and requestUI followed its return by 8.9s.
// Both bounds are absolute. No timer, retransmission or local claim grants the screen.
const BMW_INITIAL_RETURN_LIMIT: Duration = Duration::from_secs(60);
const BMW_AFTER_OVERLAY: Duration = Duration::from_secs(15);

fn unique_fields(entry: &Value, keys: &[&str]) -> bool {
    entry.as_dict().is_some_and(|fields| keys.iter().all(|key|
        fields.iter().filter(|(k, _)| k.as_str() == Some(*key)).count() == 1))
}

#[derive(Clone, Default, Debug)]
pub struct Modes {
    initial_screen_return: Option<InitialScreenReturn>,
    resources: [Resource; 2],
    apps: [i64; 3],
    speech: i64,
    playback_enabled: bool,
    // Until the first ccNC media sender is installed, an Untake only frees the slot.
    ccnc: bool,
    ccnc_parking: CcncParking,
    ccnc_waiting_for_media: bool,
    aibox: bool,
    receiver_audio_taken: bool,
    receiver_screen_requested: bool,
    revision: u64,
    screen_grant_generation: u64,
    // Only the most recent changeModes can pair with an immediately following requestUI.
    returned_screen_grant: Option<u64>,
    screen_permanent_generation: u64,
    m2pro_video: M2ProVideo,
    pub(crate) lincoln: bool,
    // The temporary transport is only valid until the authenticated handoff is committed.
    m2pro_retained_transport: Option<u64>,
    pub(crate) m2pro_return: Option<crate::screen::keyframe::ReturnWindow>,
    audio_epoch: u64,
    audio_change_epoch: u64,
    speech_epoch: u64,
    audio_borrow_epoch: u64,
    // Receiver speech can preempt the app without reclaiming main audio.
    speech_borrow: Option<u64>,
    phone_epoch: u64,
    pending_call_borrow: Option<(u64, u64)>,
    navigation_epoch: u64,
    navigation_receiver_epoch: u64,
    unconfirmed_navigation: Option<UnconfirmedNavigation>,
}

#[derive(Clone, Copy, Debug)]
pub(crate) enum UnconfirmedNavigation { MayDiffer, MayHaveReleased }

#[derive(Clone, Debug)]
pub struct SpeechLease { generation:u64, borrow_generation:u64, phone_epoch:u64, borrowed:bool, mode:i64 }
impl SpeechLease {
    pub fn valid(&self, modes: &Modes) -> bool {
        modes.speech_epoch == self.generation && modes.audio_borrow_epoch == self.borrow_generation
            && modes.phone_epoch == self.phone_epoch && modes.apps[0] == 1
            && modes.speech == self.mode && modes.audio_owned()
    }
}
#[derive(Clone, Debug)]
pub struct NavigationLease { generation:u64 }
impl NavigationLease { pub(crate) fn generation(&self) -> u64 { self.generation } }
impl NavigationLease { pub fn valid(&self,modes:&Modes)->bool { modes.navigation_epoch==self.generation && modes.apps[2]==1 } }
#[derive(Clone)]
pub(crate) struct NavigationAudioLease(u64);
impl NavigationAudioLease {
    pub(crate) fn valid(&self, modes: &Modes) -> bool {
        modes.apps[2] != 2 && modes.navigation_receiver_epoch == self.0
    }
}
#[derive(Clone)]
pub(crate) struct AuxTransition { base:(u64,u64,u64), next:Modes, speech:bool }
impl AuxTransition {
    pub fn declaration(&self)->Vec<u8> { self.next.declaration() }

    pub(crate) fn main_audio_owners(&self) -> (i64, i64) {
        let audio = &self.next.resources[1];
        (audio.current, audio.permanent)
    }
}

pub(crate) struct CallAudioLease { phone: u64, audio: u64 }

impl CallAudioLease {
    pub fn valid(&self, modes: &Modes) -> bool {
        modes.call_audio_epochs() == (self.phone, self.audio) && modes.phone_entity() == 1 && modes.audio_owned()
    }
}

pub(crate) struct CallAudioTransition {
    base: (u64, u64),
    speech: Option<u64>,
    next: Modes,
    transfer_audio: bool,
}

impl CallAudioTransition {
    pub fn declaration(&self) -> Vec<u8> { self.next.declaration() }

    pub(crate) fn is_current(&self, modes: &Modes) -> bool {
        modes.call_audio_epochs() == self.base && self.speech.is_none_or(|epoch| epoch == modes.speech_epoch)
    }
}

impl Modes {
    pub(crate) fn call_audio_epochs(&self) -> (u64, u64) { (self.phone_epoch, self.audio_borrow_epoch) }
    pub(crate) fn call_borrow_epochs(&self) -> (u64, u64, u64) {
        (self.phone_epoch, self.audio_borrow_epoch, self.speech_epoch)
    }

    pub(crate) fn call_audio_begin(&self) -> Option<(CallAudioTransition, CallAudioLease)> {
        if self.apps[1] != 0 || self.apps[0] != 0 || self.audio_owned() || self.resources[1].permanent != 2 {
            return None;
        }
        let mut next = self.clone();
        let request = Value::dict(vec![("transferType", Value::int(3)),
            ("transferPriority", Value::int(USER_INITIATED)), ("unborrowConstraint", Value::int(ANYTIME))]);
        if !next.resources[1].request(&request, 1) { return None; }
        next.set_phone_entity(1);
        next.audio_borrow_epoch = self.audio_borrow_epoch.wrapping_add(1);
        let (phone, audio) = next.call_audio_epochs();
        next.pending_call_borrow = Some((phone, audio));
        Some((CallAudioTransition { base: self.call_audio_epochs(), speech: Some(self.speech_epoch), next, transfer_audio: true }, CallAudioLease { phone, audio }))
    }

    pub(crate) fn call_audio_end(&self, lease: &CallAudioLease) -> Option<CallAudioTransition> {
        if self.phone_epoch != lease.phone || self.phone_entity() != 1 { return None; }
        let mut next = self.clone();
        let transfer_audio = self.audio_borrow_epoch == lease.audio;
        if transfer_audio {
            if !next.resources[1].request(&Value::dict(vec![("transferType", Value::int(4))]), 1) { return None; }
            next.audio_borrow_epoch = self.audio_borrow_epoch.wrapping_add(1);
        }
        next.set_phone_entity(0);
        next.pending_call_borrow = None;
        Some(CallAudioTransition { base: self.call_audio_epochs(), speech: None, next, transfer_audio })
    }

    pub(crate) fn commit_call_audio(&mut self, proposal: &CallAudioTransition) -> bool {
        if !proposal.is_current(self) {
            return false;
        }
        if proposal.transfer_audio {
            self.resources[1] = proposal.next.resources[1].clone();
            self.audio_borrow_epoch = proposal.next.audio_borrow_epoch;
            self.speech_borrow = None;
            self.audio_epoch = self.audio_epoch.wrapping_add(1);
        }
        self.set_phone_entity(proposal.next.phone_entity());
        self.pending_call_borrow = proposal.next.pending_call_borrow;
        self.audio_change_epoch = self.audio_change_epoch.wrapping_add(1);
        true
    }

    pub(crate) fn enable_call_audio(&mut self, lease: &CallAudioLease) -> bool {
        if !lease.valid(self) || self.pending_call_borrow != Some(self.call_audio_epochs()) {
            return false;
        }
        self.pending_call_borrow = None;
        true
    }

    pub(crate) fn speech_begin(&self,user:bool)->Option<(AuxTransition,SpeechLease)> {
        self.speech_begin_mode(user, 1)
    }

    pub(crate) fn recognition_begin(&self)->Option<(AuxTransition,SpeechLease)> {
        self.speech_begin_mode(true, 2) // R14G17 kAirPlaySpeechMode_Recognizing
    }

    fn speech_begin_mode(&self,user:bool,mode:i64)->Option<(AuxTransition,SpeechLease)> {
        if self.apps[0]!=0 || self.speech!=-1 || self.phone_entity()!=0 { return None; }
        let mut next=self.clone();
        let borrowed = !self.audio_owned() || self.speech_borrow == Some(self.audio_borrow_epoch);
        if !self.audio_owned() {
            // A temporary reply never takes permanent media ownership or interrupts
            // an accessory borrowing our permanent resource.
            if self.resources[1].permanent!=2 {return None;}
            let request=Value::dict(vec![("transferType",Value::int(3)),
                ("transferPriority",Value::int(if user {USER_INITIATED} else {ANYTIME})),
                ("unborrowConstraint",Value::int(ANYTIME))]);
            if !next.resources[1].request(&request,1) {return None;}
        }
        next.apps[0]=1; next.speech=mode; next.speech_epoch=self.speech_epoch.wrapping_add(1);
        next.audio_borrow_epoch=self.audio_borrow_epoch.wrapping_add(1);
        // Adopt an outstanding speech hold on rapid wake, never a call or media grant.
        next.speech_borrow = borrowed.then_some(next.audio_borrow_epoch);
        let lease=SpeechLease{generation:next.speech_epoch,borrow_generation:next.audio_borrow_epoch,phone_epoch:self.phone_epoch,borrowed,mode};
        Some((AuxTransition{base:self.aux_generations(),next,speech:true},lease))
    }
    pub(crate) fn speech_end(&self,lease:&SpeechLease)->Option<AuxTransition> {
        let clear = self.speech_epoch == lease.generation && self.apps[0] == 1 && self.speech == lease.mode;
        let release = lease.borrowed && self.audio_borrow_epoch == lease.borrow_generation
            && self.speech_borrow == Some(lease.borrow_generation) && self.audio_owned()
            && self.resources[1].permanent == 2;
        if !clear && !release { return None; }
        let mut next = self.clone();
        if release {
            if !next.resources[1].request(&Value::dict(vec![("transferType",Value::int(4))]),1) { return None; }
            next.speech_borrow = None;
            next.audio_borrow_epoch = self.audio_borrow_epoch.wrapping_add(1);
        }
        if clear {
            next.apps[0] = 0;
            next.speech = -1;
            next.speech_epoch = self.speech_epoch.wrapping_add(1);
        }
        Some(AuxTransition{base:self.aux_generations(),next,speech:true})
    }
    pub(crate) fn navigation_begin(&self)->Option<(AuxTransition,NavigationLease)> {
        (self.apps[2] == 0).then(|| self.navigation_claim())
    }
    pub(crate) fn navigation_reassert(&self, lease: &NavigationLease) -> Option<(AuxTransition, NavigationLease)> {
        lease.valid(self).then(|| self.navigation_claim())
    }
    fn navigation_claim(&self) -> (AuxTransition, NavigationLease) {
        let mut next=self.clone(); next.apps[2]=1; next.navigation_epoch=self.navigation_epoch.wrapping_add(1);
        let lease=NavigationLease{generation:next.navigation_epoch};
        (AuxTransition{base:self.aux_generations(),next,speech:false},lease)
    }
    pub(crate) fn navigation_end(&self,lease:&NavigationLease)->Option<AuxTransition> {
        if !lease.valid(self) {return None;}
        let mut next=self.clone(); next.apps[2]=0; next.navigation_epoch=self.navigation_epoch.wrapping_add(1);
        Some(AuxTransition{base:self.aux_generations(),next,speech:false})
    }
    pub(crate) fn reconcile_unconfirmed_navigation(&self, receiver_epoch: u64) -> Option<AuxTransition> {
        (self.navigation_receiver_epoch == receiver_epoch && self.apps[2] == 0 && self.unconfirmed_navigation.is_some())
            .then(|| AuxTransition { base: self.aux_generations(), next: self.clone(), speech: false })
    }
    pub(crate) fn navigation_receiver_epoch(&self) -> u64 { self.navigation_receiver_epoch }
    pub(crate) fn navigation_needs_reassertion(&self) -> bool {
        matches!(self.unconfirmed_navigation, Some(UnconfirmedNavigation::MayHaveReleased))
    }
    pub(crate) fn publish_navigation(&mut self, proposal: &AuxTransition) -> Option<UnconfirmedNavigation> {
        // A later claim write does not resolve a previously unacknowledged release.
        let may_have_released = self.navigation_needs_reassertion() || (self.apps[2] == 1 && proposal.next.apps[2] == 0);
        self.unconfirmed_navigation.replace(if may_have_released {
            UnconfirmedNavigation::MayHaveReleased
        } else {
            UnconfirmedNavigation::MayDiffer
        })
    }
    pub(crate) fn reject_navigation(&mut self, proposal: &AuxTransition, previous: Option<UnconfirmedNavigation>) {
        if self.aux_transition_current(proposal) { self.unconfirmed_navigation = previous; }
    }
    pub(crate) fn wire_navigation(&self, native_pending: bool) -> Option<i64> {
        (!native_pending && self.unconfirmed_navigation.is_none()).then_some(self.apps[2])
    }
    pub(crate) fn navigation_audio(&self) -> Option<NavigationAudioLease> {
        (self.apps[2] != 2).then_some(NavigationAudioLease(self.navigation_receiver_epoch))
    }
    fn aux_generations(&self)->(u64,u64,u64) {(self.speech_epoch,self.audio_borrow_epoch,self.navigation_epoch)}
    pub(crate) fn navigation_write_current(&self, proposal: &AuxTransition) -> bool {
        // A full declaration queued behind another command must not undo its changes.
        // After the write, the ACK still commits only appStateID 3.
        let next = &proposal.next;
        self.aux_transition_current(proposal) && self.resources == next.resources
            && self.apps[..2] == next.apps[..2] && self.speech == next.speech
    }
    pub(crate) fn aux_transition_current(&self, proposal: &AuxTransition) -> bool {
        let base = self.aux_generations();
        if proposal.speech {
            base.0 == proposal.base.0 && base.1 == proposal.base.1
                && (proposal.next.apps[0] != 1 || self.phone_epoch == proposal.next.phone_epoch)
        } else {
            base.2 == proposal.base.2
        }
    }
    pub(crate) fn speech_write_current(&self, proposal: &AuxTransition) -> bool {
        proposal.speech && self.aux_transition_current(proposal)
            && self.resources[0] == proposal.next.resources[0] && self.phone_entity() == proposal.next.phone_entity()
    }
    pub(crate) fn commit_aux(&mut self,proposal:&AuxTransition)->bool {
        // Only changed domains invalidate an acknowledged proposal. Merge the
        // touched fields so a receiver screen/other-app update is never reverted.
        // A return ACK can settle the same hold even if receiver speech changed
        // during the round trip. Every new local start advances the audio epoch.
        let returning = proposal.speech && proposal.next.audio_borrow_epoch != proposal.base.1
            && proposal.next.speech_borrow.is_none() && !proposal.next.audio_owned();
        let same_speech = self.speech_epoch == proposal.base.0;
        if !self.aux_transition_current(proposal)
            && !(returning && self.audio_borrow_epoch == proposal.base.1) { return false; }
        if proposal.speech {
            self.resources[1]=proposal.next.resources[1].clone();
            if same_speech {
                self.apps[0]=proposal.next.apps[0];
                self.speech=proposal.next.speech; self.speech_epoch=proposal.next.speech_epoch;
            }
            self.speech_borrow = proposal.next.speech_borrow;
            self.audio_borrow_epoch=proposal.next.audio_borrow_epoch;
            self.audio_epoch=self.audio_epoch.wrapping_add(1);
            self.audio_change_epoch=self.audio_change_epoch.wrapping_add(1);
        } else {
            self.apps[2] = proposal.next.apps[2];
            self.navigation_epoch = proposal.next.navigation_epoch;
            self.unconfirmed_navigation = None;
        }
        true
    }
    pub fn initial() -> Self { Self { speech: -1, playback_enabled: true, ..Self::default() } }
    pub fn box_initial() -> Self {
        let mut value = Self::initial();
        value.resources[1] = Resource::owned(2, ANYTIME, ANYTIME);
        value
    }
    pub fn audio_owned(&self) -> bool { self.resources[1].current == 1 }
    // Split speech releases the media transition lock while its temporary
    // grant remains live. Calls must wait for the return and borrow separately.
    pub(crate) fn call_can_use_main_audio(&self) -> bool {
        self.audio_can_send() && self.speech_borrow != Some(self.audio_borrow_epoch)
    }
    pub(crate) fn audio_can_send(&self) -> bool {
        // The remote borrow has been acknowledged, but the old sender still has the slot.
        self.audio_owned() && self.pending_call_borrow != Some(self.call_audio_epochs())
    }
    pub(crate) fn media_rebuild_epoch(&self) -> Option<u64> {
        (self.audio_can_send() && !(self.apps[0] == 1 && matches!(self.speech, 1 | 2))).then_some(self.audio_borrow_epoch)
    }
    pub fn audio_change_epoch(&self) -> u64 { self.audio_change_epoch }
    pub fn audio_claim(&self, user_initiated: bool) -> Option<(u64, Self)> {
        if !self.playback_enabled || self.audio_owned() || (self.receiver_audio_taken && !user_initiated) { return None; }
        let mut next = self.clone();
        let priority = if user_initiated { USER_INITIATED } else { ANYTIME };
        if !next.resources[1].take_by(1, priority, ANYTIME, ANYTIME) { return None; }
        Some((self.audio_epoch, next))
    }
    pub fn commit_audio_claim(&mut self, epoch: u64, claim: &Self) -> bool {
        if self.audio_epoch != epoch { return false; }
        self.resources[1] = claim.resources[1].clone();
        self.receiver_audio_taken = false;
        self.audio_epoch = self.audio_epoch.wrapping_add(1);
        self.audio_borrow_epoch = self.audio_borrow_epoch.wrapping_add(1);
        self.speech_borrow = None;
        true
    }
    pub fn screen_owned(&self) -> bool { self.resources[0].current == 1 }
    pub(crate) fn ccnc_screen_owners(&self) -> Option<(i64, i64)> {
        let screen = &self.resources[0];
        self.ccnc.then_some((screen.current, screen.permanent))
    }
    fn sole_anonymous_screen_hold(&self) -> bool {
        let screen = &self.resources[0];
        screen.current == 2 && screen.permanent == 1 &&
            matches!(screen.borrows.as_slice(), [Borrow { id: BorrowId::Anonymous, unborrow: NEVER, .. }])
    }

    pub(crate) fn configure_initial_screen_return(&mut self, info: &Value, profile: &str, desktop: bool, skip_handoff: bool) {
        if profile != "bmw_id85" || desktop || skip_handoff || self.receiver_screen_requested ||
            !self.sole_anonymous_screen_hold() { return; }
        let Some(entries) = info.get("modes").and_then(|m| m.get("resources")).and_then(Value::as_array) else { return; };
        let mut screen = entries.iter().filter(|v| resource_id(v) == Some(0));
        let Some(entry) = screen.next() else { return; };
        if screen.next().is_none() && unique_fields(entry, &["resourceID", "transferType", "transferPriority", "unborrowConstraint", "borrowID"]) &&
            integer(entry, "transferType") == Some(3) &&
            priority(entry) == Some(USER_INITIATED) && entry.get("borrowID").and_then(Value::as_str) == Some("") {
            self.initial_screen_return = Some(InitialScreenReturn::Anonymous);
            crate::emit_log("MODES: BMW /info main screen borrowID=empty unborrow=1000");
        }
    }

    // Runs on checked_change's staged copy, after ordinary borrowID matching.
    // Take/Untake, anonymous or ambiguous live transactions retire the exception.
    fn observe_initial_screen_return(&mut self, entry: &Value, before: &Resource, received: Instant, single: bool) {
        use InitialScreenReturn::AwaitingUi;
        let Some(pending) = self.initial_screen_return.take() else { return; };
        if !single || !unique_fields(entry, &["resourceID", "transferType", "borrowID"]) { return; }
        let Some(id @ (BorrowId::Text(_) | BorrowId::Number(_))) = BorrowId::parse(entry) else { return; };
        let transfer = integer(entry, "transferType");
        let unchanged = self.resources[0] == *before;
        let AwaitingUi(mut evidence) = pending else {
            if transfer == Some(4) && unchanged && !self.receiver_screen_requested && self.sole_anonymous_screen_hold() {
                self.initial_screen_return = Some(AwaitingUi(BmwScreenReturn {
                    since: received, returned: vec![id], held_since: Vec::new(), overlay_at: None,
                }));
            }
            return;
        };
        let age = received.saturating_duration_since(evidence.since);
        if transfer == Some(4) && !unchanged &&
            evidence.held_since.iter().any(|(held, since)| *held == id && received <= *since) {
            // The ordinary matching on this staged copy already popped the new borrow.
            self.resources[0] = before.clone();
            self.initial_screen_return = Some(AwaitingUi(evidence));
            crate::emit_log("MODES: BMW stale overlay return ignored while screen still borrowed");
            return;
        }
        if age > BMW_INITIAL_RETURN_LIMIT { return; }
        match transfer {
            Some(4) if unchanged && evidence.returned.contains(&id) => {
                crate::emit_log("MODES: BMW initial screen duplicate unborrow ignored; deadline unchanged");
            }
            _ if received < evidence.overlay_at.unwrap_or(evidence.since) => return,
            Some(4) if unchanged && evidence.overlay_at.is_none() && age <= BMW_RETURN_PAIR && evidence.returned.len() == 1 => {
                // Different IDs are not duplicates. Require a complete named cycle.
                crate::emit_log("MODES: BMW distinct startup returns; immediate UI match disabled");
                evidence.returned.push(id);
            }
            Some(3) if unique_fields(entry, &["transferPriority", "unborrowConstraint"]) &&
                priority(entry) == Some(USER_INITIATED) && constraint(entry, "unborrowConstraint") == Some(NEVER) => {
                if !unchanged {
                    evidence.held_since.push((id, received));
                    evidence.overlay_at = Some(received);
                }
            }
            Some(4) if !unchanged && evidence.overlay_at.is_some() && before.borrows.iter().any(|b| b.id == id) => {
                evidence.held_since.retain(|(held, _)| *held != id);
                evidence.overlay_at = Some(received);
                if !evidence.returned.contains(&id) {
                    if evidence.returned.len() >= 64 { return; }
                    evidence.returned.push(id);
                }
            }
            _ => return,
        }
        if !unchanged {
            crate::emit_log(&format!("MODES: BMW initial screen overlay transfer={transfer:?} remaining={} age_ms={}",
                self.resources[0].borrows.len(), age.as_millis()));
        }
        self.initial_screen_return = Some(AwaitingUi(evidence));
    }

    pub(crate) fn receiver_main_ui(&mut self, command: &Value, received: Instant) {
        // A deep link (e.g. mobilephone:) is not the explicit home request seen in #565.
        if matches!(&self.initial_screen_return, Some(InitialScreenReturn::AwaitingUi(_))) {
            let home = (command.get("params").is_none() || unique_fields(command, &["params"])) &&
                [Some(command), command.get("params")].into_iter().flatten().all(|v|
                v.as_dict().is_some() && v.get("url").map_or(true, |url|
                    unique_fields(v, &["url"]) && url.as_str() == Some("")));
            if !home {
                crate::emit_log("MODES: BMW initial screen return ignored non-home requestUI");
                return;
            }
        }
        self.receiver_request_ui_at(received);
    }

    // Only a main-display request from the receiver can complete this pair.
    pub(crate) fn receiver_request_ui_at(&mut self, received: Instant) {
        if let Some(InitialScreenReturn::AwaitingUi(r)) = &self.initial_screen_return {
            let anchor = r.overlay_at.unwrap_or(r.since);
            // The event and control readers can queue behind the same modes lock.
            let Some(delta) = received.checked_duration_since(anchor) else { return; };
            let age = received.saturating_duration_since(r.since);
            let delayed = r.overlay_at.is_some();
            // A camera still holding the screen always wins. Once it returns,
            // require a strictly newer home request even inside the first second.
            if !self.sole_anonymous_screen_hold() || delayed && delta.is_zero() {
                crate::emit_log(&format!("MODES: BMW initial screen requestUI deferred remaining={} age_ms={}",
                    self.resources[0].borrows.len(), age.as_millis()));
                return;
            }
            let valid = if delayed {
                delta <= BMW_AFTER_OVERLAY && anchor.elapsed() <= BMW_AFTER_OVERLAY &&
                    age <= BMW_INITIAL_RETURN_LIMIT && r.since.elapsed() <= BMW_INITIAL_RETURN_LIMIT
            } else {
                r.returned.len() == 1 && !self.receiver_screen_requested && delta <= BMW_RETURN_PAIR &&
                    r.since.elapsed() <= BMW_RETURN_PAIR
            };
            self.initial_screen_return = None;
            if valid {
                let before = self.resources[0].clone();
                self.resources[0].borrows.clear();
                self.resources[0].current = self.resources[0].permanent;
                self.receiver_screen_requested = true;
                self.track_screen_change(&before);
            }
            crate::emit_log(&format!("MODES: BMW /info borrowID=empty main requestUI delayed={delayed} accepted={valid} age_ms={} since_return_ms={} remaining={}",
                age.as_millis(), delta.as_millis(), self.resources[0].borrows.len()));
        }
        self.request_ui();
    }

    pub(crate) fn set_receiver_profile(&mut self, profile: &str) {
        self.lincoln = profile == "lincoln_generic";
    }
    pub(crate) fn m2pro_locked_initial_screen(&self) -> bool {
        self.resources[0] == Resource::owned(2, NEVER, NEVER)
    }
    pub(crate) fn prepare_m2pro_video(&mut self, verified: bool) {
        if verified && self.m2pro_locked_initial_screen() {
            self.m2pro_video = M2ProVideo::PendingSetup;
        }
    }
    pub(crate) fn begin_main_setup(&mut self, revision: u64) -> bool {
        if self.main_transport_generation() != revision { return false; }
        if self.m2pro_video != M2ProVideo::Disabled {
            self.m2pro_video = M2ProVideo::Waiting(std::time::Instant::now());
            crate::emit_log("M2PRO: opening type 110 with receiver ownership, waiting for main forceKeyFrame");
        }
        self.can_open_main(revision)
    }
    pub(crate) fn accept_m2pro_keyframe_request(&mut self, received: std::time::Instant) -> bool {
        if !matches!(self.m2pro_video, M2ProVideo::Waiting(start) if received >= start) { return false; }
        self.m2pro_video = M2ProVideo::Streaming;
        true
    }
    pub(crate) fn defer_m2pro_video(&mut self, received: std::time::Instant) -> bool {
        if !matches!(self.m2pro_video, M2ProVideo::Waiting(start) if received >= start) { return false; }
        self.m2pro_video = M2ProVideo::Handoff(received);
        true
    }
    pub(crate) fn pending_m2pro_handoff(&self) -> Option<std::time::Instant> {
        if let M2ProVideo::Handoff(received) = self.m2pro_video { Some(received) } else { None }
    }
    pub(crate) fn resume_m2pro_video(&mut self, received: std::time::Instant) -> bool {
        if self.pending_m2pro_handoff() != Some(received) { return false; }
        self.m2pro_video = M2ProVideo::Streaming;
        true
    }
    pub(crate) fn replace_m2pro_probe(&mut self) -> bool {
        let Some(old) = self.m2pro_retained_transport else { return false; };
        if !self.screen_owned() || old == self.screen_grant_generation { return false; }
        self.m2pro_retained_transport = Some(self.screen_grant_generation);
        crate::emit_log(&format!("M2PRO: first Untake replacing prebuilt type 110 transport={old} grant={}",
            self.screen_grant_generation));
        true
    }
    pub(crate) fn m2pro_replacement(&self) -> bool {
        self.m2pro_retained_transport == Some(self.screen_grant_generation)
    }
    pub(crate) fn main_transport_generation(&self) -> u64 {
        self.m2pro_retained_transport.unwrap_or(self.screen_grant_generation)
    }
    pub(crate) fn m2pro_transport(&self) -> bool {
        self.m2pro_video != M2ProVideo::Disabled || self.m2pro_retained_transport.is_some()
    }
    pub(crate) fn owns_main_transport(&self, revision: u64) -> bool {
        self.screen_owned() && self.main_transport_generation() == revision
    }
    pub(crate) fn can_open_main(&self, revision: u64) -> bool {
        self.main_transport_generation() == revision && (self.screen_owned() || self.m2pro_video != M2ProVideo::Disabled)
    }
    pub(crate) fn main_video_allowed(&self) -> bool {
        (self.screen_owned() && self.ccnc_return().is_none()) || self.m2pro_video == M2ProVideo::Streaming
    }
    pub(crate) fn ccnc_return(&self) -> Option<(u64, tokio::time::Instant)> {
        match self.ccnc_parking {
            CcncParking::Returned(since) if self.screen_owned() => Some((self.screen_grant_generation, since)),
            _ => None,
        }
    }
    pub(crate) fn ccnc_video_installed(&mut self) {
        if self.ccnc { self.ccnc_parking = CcncParking::Idle; }
    }
    fn observe_ccnc_borrow(&mut self, row: &Value) {
        if !self.ccnc || matches!(self.ccnc_parking, CcncParking::NotInstalled) { return; }
        let screen = &self.resources[0];
        match integer(row, "transferType") {
            Some(1) if screen.borrows.is_empty() => self.ccnc_parking = CcncParking::Idle,
            Some(4) if screen.current == 2 && screen.permanent == 2 && screen.borrows.is_empty() =>
                self.ccnc_parking = CcncParking::Idle,
            // A Take, a snapshot or an ordinary interrupt alone is not camera evidence.
            Some(3) if screen.current == 2 && screen.permanent == 1 &&
                priority(row) == Some(USER_INITIATED) => {
                // #608: a standalone 360 view uses 500/500 with a 12-byte text ID.
                // This is a receiver signature, not authority to take the screen.
                // The exact ID must still be returned through normal arbitration.
                let release = constraint(row, "unborrowConstraint");
                let surround_view = release == Some(USER_INITIATED) &&
                    unique_fields(row, &["resourceID", "transferType", "transferPriority", "unborrowConstraint", "borrowID"]) &&
                    row.get("borrowID").and_then(Value::as_str).is_some_and(|id| id.len() == 12 && !id.trim().is_empty());
                if release == Some(NEVER) || surround_view {
                    self.ccnc_parking = CcncParking::Borrowed;
                }
            }
            _ => {}
        }
    }
    pub(crate) fn can_write_main(&self, revision: u64) -> bool {
        self.main_transport_generation() == revision && self.main_video_allowed()
    }
    pub fn screen_generation(&self) -> u64 { self.revision }
    pub fn screen_grant_generation(&self) -> u64 { self.screen_grant_generation }
    pub(crate) fn returned_screen_grant(&self) -> Option<u64> {
        self.returned_screen_grant.filter(|&grant| self.can_restore_screen(grant))
    }
    // A temporary receiver borrow replaces the main transport but leaves the
    // phone's permanent grant intact. Take/Untake must break this continuity.
    pub(crate) fn phone_screen_lease(&self) -> Option<u64> {
        let screen = &self.resources[0];
        (screen.permanent == 1 && (screen.current == 1 || (screen.current == 2 && !screen.borrows.is_empty())))
            .then_some(self.screen_permanent_generation)
    }
    fn track_screen_change(&mut self, before: &Resource) {
        let after = &self.resources[0];
        if before.permanent != after.permanent {
            self.screen_permanent_generation = self.screen_permanent_generation.wrapping_add(1);
            // A permanent Take/Untake between camera borrows cannot cancel the
            // pending debounce. The final Unborrow can leave a free slot (0)
            // until response_at reclaims it after constructing the ACK.
            let parked = matches!(self.ccnc_parking, CcncParking::Borrowed) &&
                (!after.borrows.is_empty() || before.current == 0 && after.current == 1);
            if self.ccnc && !parked && !matches!(self.ccnc_parking, CcncParking::NotInstalled) {
                self.ccnc_parking = CcncParking::Idle;
            }
        }
        if before != after {
            self.revision = self.revision.wrapping_add(1);
        }
        // Constraint updates still supersede a pending modes declaration. Only a change
        // of holder invalidates the grant attached to a pending or installed video stream.
        if before.current != after.current {
            // A second hold during debounce cancels that grant. Only the final
            // matching return starts a new interval, even for overlapping IDs.
            if matches!(self.ccnc_parking, CcncParking::Borrowed | CcncParking::Returned(_)) {
                self.ccnc_parking = if after.current == 1 && after.borrows.is_empty() {
                    CcncParking::Returned(tokio::time::Instant::now())
                } else { CcncParking::Borrowed };
            }
            self.m2pro_retained_transport = None;
            self.m2pro_return = None;
            self.screen_grant_generation = self.screen_grant_generation.wrapping_add(1);
        }
    }
    pub fn diagnostics(&self) -> String {
        let r = &self.resources[0];
        format!("screen={}/{} revision={} take={} borrow={} unborrow={} borrows={} audio={}/{} grant={}",
            r.current,r.permanent,self.revision,r.take,r.borrow,r.unborrow_constraint(),r.borrows.len(),
            self.resources[1].current,self.resources[1].permanent,self.screen_grant_generation)
    }

    /// /info.modes can mix permanent ownership snapshots and initial Take/Borrow
    /// declarations. Only live changeModes requests require every row to be a transfer.
    pub fn from_info(info: &Value, enable_audio: bool, box_bootstrap: bool) -> Self {
        Self::from_info_with_audio_policy(info, enable_audio, box_bootstrap, false)
    }

    pub fn from_info_with_audio_policy(info: &Value, enable_audio: bool, box_bootstrap: bool, defer_audio: bool) -> Self {
        crate::resource_trace::info_modes("RESOURCE INFO_MODES", info.get("modes"));
        let fallback = if defer_audio || (box_bootstrap && !enable_audio) { Self::box_initial() } else { Self::initial() };
        let mut value = match info.get("modes") {
            Some(params) => match Self::read_initial(params) {
                Some((value, _)) => value,
                None => { crate::emit_log("MODES: invalid /info.modes; using compatibility defaults"); fallback }
            },
            None => fallback,
        };
        value.playback_enabled = enable_audio;
        crate::emit_log(&format!("MODES: initial receiver constraints {}", value.diagnostics()));
        // Like CatPlay's overlay: obtain screen when its declared constraints permit it.
        value.resources[0].take_by(1, ANYTIME, ANYTIME, ANYTIME);
        // The user enabled application playback. Never override a receiver's Never constraint or
        // an uninterruptible borrow; publish this local decision with modesChanged, not changeModes.
        if enable_audio && !defer_audio { value.resources[1].take_by(1, USER_INITIATED, ANYTIME, ANYTIME); }
        crate::emit_log(&format!("MODES: initial source={} screen={}/{} audio={}/{} playback={enable_audio}",
            if info.get("modes").is_some() { "/info.modes" } else { "compatibility" },
            value.resources[0].current, value.resources[0].permanent,
            value.resources[1].current, value.resources[1].permanent));
        value
    }

    /// IDC23 publishes the receiver's initial screen ownership before requesting it.
    pub fn id9_initial(info: &Value, enable_audio: bool, trace: &str) -> Self {
        Self::screen_initial(info, enable_audio, trace, false)
    }

    pub(crate) fn screen_initial(info: &Value, enable_audio: bool, trace: &str, defer_audio: bool) -> Self {
        Self::screen_initial_with_base(info, enable_audio, trace, defer_audio, Self::initial())
    }

    pub(crate) fn aibox_initial(info: &Value, enable_audio: bool) -> Self {
        // A partial /info (including an audio-only snapshot) is not a screen grant.
        let mut base = Self::box_initial();
        base.resources[0] = Resource::owned(2, ANYTIME, ANYTIME);
        let mut value = Self::screen_initial_with_base(info, enable_audio, "AIBox", true, base);
        value.aibox = true;
        value
    }

    pub(crate) fn ccnc_initial(info: &Value, enable_audio: bool) -> Self {
        // A release-only /info row has no owner. Start from the receiver, while
        // still honouring explicit permanent owners, borrows and constraints.
        let mut value = Self::screen_initial_with_base(info, enable_audio, "HYUNDAI-CCNC", true, Self::box_initial());
        value.ccnc = true;
        value.ccnc_waiting_for_media = true;
        value
    }

    pub(crate) fn ccnc_media_installed(&mut self) { self.ccnc_waiting_for_media = false; }

    fn screen_initial_with_base(info: &Value, enable_audio: bool, trace: &str, defer_audio: bool, base: Self) -> Self {
        let raw = info.get("modes");
        crate::resource_trace::info_modes(&format!("{trace} INFO_MODES"), raw);
        let (mut value, fields, source) = match raw.and_then(|params| Self::read_initial_into(params, base)) {
            Some((value, fields)) => (value, fields, "receiver"),
            None => {
                let mut value = Self::initial();
                value.resources[0] = Resource::owned(2, ANYTIME, ANYTIME);
                value.resources[1] = Resource::owned(2, ANYTIME, ANYTIME);
                (value, ResourceFields::default(), if raw.is_none() { "default_missing" } else { "default_invalid" })
            }
        };
        crate::emit_log(&format!("{trace} INITIAL_MODES source={source} screen_defaults={} {}",
            fields.defaults(), value.diagnostics()));
        value.playback_enabled = enable_audio;
        // A screen-only /info must not inherit Resource::default()'s phone ownership.
        if defer_audio && !["resources", "initialPermanentEntity"].iter().any(|key|
            raw.and_then(|m| m.get(key)).and_then(Value::as_array)
                .is_some_and(|rows| rows.iter().any(|row| resource_id(row) == Some(1)))) {
            value.resources[1] = Resource::owned(2, ANYTIME, ANYTIME);
        }
        if enable_audio && !defer_audio { value.resources[1].take_by(1, USER_INITIATED, ANYTIME, ANYTIME); }
        value
    }

    pub(crate) fn box_media_allowed(&self, explicit: bool) -> bool {
        (explicit || !self.receiver_audio_taken) && self.resources[1].borrows.is_empty()
            && self.apps[0] != 1 && self.apps[1] != 1
    }

    fn read_initial(params: &Value) -> Option<(Self, ResourceFields)> {
        Self::read_initial_into(params, Self::initial())
    }

    fn read_initial_into(params: &Value, mut next: Self) -> Option<(Self, ResourceFields)> {
        params.as_dict()?;
        let mut fields: [ResourceFields; 2] = Default::default();
        if let Some(values) = params.get("initialPermanentEntity") {
            let entries = values.as_array()?;
            if entries.len() > 2 { return None; }
            for v in entries {
                let id = resource_id(v)?;
                fields[id].merge_owner(&mut next.resources[id], v)?;
            }
        }
        if let Some(values) = params.get("resources") {
            let entries = values.as_array()?;
            if entries.len() > 8 { return None; }
            // /info can put permanent owners beside transfers. Establish all
            // bases first so a later snapshot cannot clear an earlier Borrow.
            for v in entries.iter().filter(|v| v.get("transferType").is_none()) {
                let id = resource_id(v)?;
                if ["transferPriority", "unborrowConstraint", "borrowID"].iter().any(|key| v.get(key).is_some()) ||
                    v.get("entity").is_some_and(|current| current.as_int() != integer(v, "permanentEntity")) {
                    return None;
                }
                fields[id].merge_owner(&mut next.resources[id], v)?;
            }
            for v in entries.iter().filter(|v| v.get("transferType").is_some()) {
                let id = resource_id(v)?;
                let r = &mut next.resources[id];
                match integer(v, "transferType")? {
                    1 => {
                        *r = Resource::owned(2, optional_constraint(v, "takeConstraint")?, optional_constraint(v, "borrowConstraint")?);
                        if id == 0 { fields[0] = ResourceFields::ownership(v); }
                    }
                    3 => if id == 0 || r.permanent != 2 {
                        r.current = 2;
                        let borrow_id = BorrowId::parse(v).unwrap_or(BorrowId::UnknownInitial);
                        r.record_borrow(borrow_id, optional_constraint(v, "unborrowConstraint")?, None);
                        if id == 0 { fields[0].current = true; fields[0].unborrow = v.get("unborrowConstraint").is_some(); }
                    },
                    2 | 4 => {}, // Initial releases do not erase initialPermanentEntity.
                    _ => return None,
                }
            }
        }
        next.apply_apps(params).ok()?;
        let [screen, _] = fields;
        Some((next, screen))
    }

    pub fn snapshot(&self) -> Value {
        Value::dict(vec![
            ("resources", Value::array(self.resources.iter().enumerate().map(|(i, r)| Value::dict(vec![
                ("resourceID", Value::int(i as i64 + 1)), ("entity", Value::int(r.current)),
                ("permanentEntity", Value::int(r.permanent)),
            ])).collect())),
            ("appStates", Value::array(self.apps.iter().enumerate().map(|(i, entity)| {
                let mut fields = vec![("appStateID", Value::int(i as i64 + 1)), ("entity", Value::int(*entity))];
                if i == 0 { fields.push(("speechMode", Value::int(self.speech))); }
                Value::dict(fields)
            }).collect())),
        ])
    }
    pub(crate) fn declaration_value(&self) -> Value {
        Value::dict(vec![("type", Value::str("modesChanged")), ("params", self.snapshot())])
    }
    pub fn declaration(&self) -> Vec<u8> { bplist::encode(&self.declaration_value()) }
    pub(crate) fn phone_entity(&self) -> i64 { self.apps[1] }
    pub(crate) fn set_phone_entity(&mut self, entity: i64) {
        if entity == self.apps[1] { return; }
        self.apps[1] = entity;
        self.phone_epoch = self.phone_epoch.wrapping_add(1);
    }
    #[cfg(test)]
    pub fn change(&mut self, params: &Value) -> bool {
        self.change_at(params, std::time::Instant::now())
    }
    fn change_at(&mut self, params: &Value, received: std::time::Instant) -> bool {
        match self.checked_change(params, received) {
            Ok(()) => true,
            Err(reason) => {
                self.initial_screen_return = None;
                crate::emit_log(&format!("MODES: changeModes rejected reason={reason}"));
                false
            }
        }
    }
    fn checked_change(&mut self, params: &Value, received: std::time::Instant) -> Result<(), &'static str> {
        let mut next = self.clone();
        let mut audio_request = false;
        let mut resource_request = false;
        if params.as_dict().is_none() { return Err("params"); }
        // CatPlay ignores initialPermanentEntity in live requests. Only /info can set the base.
        if let Some(values) = params.get("resources") {
            let Some(values) = values.as_array() else { return Err("resources-type"); };
            if values.len() > 8 { return Err("resources-limit"); }
            for v in values {
                let Some(id) = resource_id(v) else { return Err("resource-id"); };
                let before = next.resources[id].clone();
                let ccnc_screen = next.ccnc && id == 0;
                if ccnc_screen && (!unique_fields(v, &["resourceID", "transferType"]) ||
                    v.get("borrowID").is_some() && !unique_fields(v, &["borrowID"])) {
                    return Err("ambiguous-screen-transfer");
                }
                if let Err(reason) = next.resources[id].checked_request(v, 2, ccnc_screen.then_some(received)) {
                    crate::emit_log(&format!("MODES: rejected resourceID={} transfer={:?} current={} permanent={} take={} borrow={} unborrow={}",
                        id + 1, integer(v, "transferType"), before.current, before.permanent,
                        before.take, before.borrow, before.unborrow_constraint()));
                    return Err(reason);
                }
                let transfer = integer(v, "transferType");
                if id == 0 {
                    // #585: AIBox can Borrow over its own initial Take. Repeating
                    // or releasing the permanent Take does not return the camera.
                    // With permanent=0 the last matching Unborrow frees the slot
                    // for the usual post-ACK local reclaim, in either packet order.
                    // #608: ccNC also interleaves permanent transfers with active
                    // camera holds. Only matching Unborrows release those holds.
                    if (next.aibox || matches!(next.ccnc_parking, CcncParking::Borrowed)) &&
                        matches!(transfer, Some(1 | 2)) && before.current == 2 &&
                        !before.borrows.is_empty() {
                        let screen = &mut next.resources[0];
                        screen.borrows = before.borrows.iter().filter(|hold|
                            !matches!(hold.id, BorrowId::UnknownInitial | BorrowId::Snapshot)
                        ).cloned().collect();
                        if !screen.borrows.is_empty() { screen.current = 2; }
                    }
                    next.observe_initial_screen_return(v, &before, received, values.len() == 1);
                }
                if matches!(transfer, Some(3 | 4)) {
                    let matched = BorrowId::parse(v).is_some_and(|key| before.borrows.iter().any(|b| b.id == key));
                    let pending = id == 0 && matches!(next.initial_screen_return, Some(InitialScreenReturn::AwaitingUi(_)));
                    crate::emit_log(&format!("MODES: resource={} borrowID_match={matched} pending_main_ui={pending} proposed_remaining={}",
                        id + 1, next.resources[id].borrows.len()));
                }
                if next.resources[id] == before && (matches!(integer(v, "transferType"), Some(3 | 4))
                    || (id == 1 && integer(v, "transferType") == Some(2))) {
                    continue; // Retransmissions and unrelated returns cannot invalidate a pending recovery.
                }
                resource_request = true;
                audio_request |= id == 1;
                if id == 0 {
                    next.receiver_screen_requested = true;
                    // Even a repeated Take with identical constraints supersedes the
                    // startup exception. Commit only if the entire request succeeds.
                    if next.m2pro_video != M2ProVideo::Disabled {
                        next.m2pro_video = M2ProVideo::Disabled;
                        if before.current == next.resources[0].current {
                            next.screen_grant_generation = next.screen_grant_generation.wrapping_add(1);
                        }
                    }
                    next.track_screen_change(&before);
                    next.observe_ccnc_borrow(v);
                }
                if id == 1 {
                    match integer(v, "transferType") {
                        Some(1) => next.receiver_audio_taken = true,
                        Some(2) => next.receiver_audio_taken = false,
                        _ => {}
                    }
                }
            }
        }
        next.apply_apps(params)?;
        let requested_app = |id| params.get("appStates").and_then(Value::as_array)
            .map(|values| values.iter().any(|v| integer(v,"appStateID")==Some(id))).unwrap_or(false);
        if audio_request {
            next.audio_borrow_epoch = self.audio_borrow_epoch.wrapping_add(1);
            next.speech_borrow = None;
        }
        let speech_changed = (self.apps[0], self.speech) != (next.apps[0], next.speech);
        if speech_changed {next.speech_epoch=self.speech_epoch.wrapping_add(1);}
        if requested_app(3) && next.apps[2] != self.apps[2] {
            next.navigation_epoch = self.navigation_epoch.wrapping_add(1);
            next.navigation_receiver_epoch = self.navigation_receiver_epoch.wrapping_add(1);
            next.unconfirmed_navigation = None;
        }
        // Even an identical receiver take supersedes a pending local audio claim.
        if resource_request || speech_changed || requested_app(2) || requested_app(3) {
            next.audio_epoch = self.audio_epoch.wrapping_add(1);
        }
        if audio_request || next.apps != self.apps || next.speech != self.speech {
            next.audio_change_epoch = self.audio_change_epoch.wrapping_add(1);
        }
        *self = next;
        Ok(())
    }
    fn apply_apps(&mut self, params: &Value) -> Result<(), &'static str> {
        if let Some(values) = params.get("appStates") {
            let Some(values) = values.as_array() else { return Err("apps-type"); };
            if values.len() > 8 { return Err("apps-limit"); }
            for v in values {
                let Some(id @ 1..=3) = integer(v, "appStateID") else { return Err("app-id"); };
                if id == 1 {
                    let Some(mode @ -1..=2) = integer(v, "speechMode") else { return Err("speech-mode"); };
                    // NotApplicable is a placeholder. None releases the sender's speech only.
                    if mode == 0 || (mode == -1 && self.apps[0] != 2) { continue; }
                    self.speech = mode;
                    self.apps[0] = if mode == -1 { 0 } else { 2 };
                } else if let Some(active) = v.get("state").and_then(Value::as_bool) {
                    if id == 2 {
                        if active && self.phone_entity() == 1 { return Err("phone-busy"); }
                        if active { self.set_phone_entity(2); }
                        else if self.phone_entity() == 2 { self.set_phone_entity(0); }
                    } else if active {
                        self.apps[id as usize - 1] = 2;
                    } else if self.apps[id as usize - 1] == 2 { self.apps[id as usize - 1] = 0; }
                } else { return Err("app-state"); }
            }
        }
        Ok(())
    }
    #[cfg(test)]
    pub fn response(&mut self, command: &Value, receiver_audio_generation: &std::sync::atomic::AtomicU64) -> Option<ModeReply> {
        self.response_at(command, receiver_audio_generation, std::time::Instant::now())
    }
    pub(crate) fn response_at(&mut self, command: &Value, receiver_audio_generation: &std::sync::atomic::AtomicU64,
                              received: std::time::Instant) -> Option<ModeReply> {
        let kind = command.get("type").and_then(Value::as_str)?;
        if kind == "modesChanged" {
            return self.ccnc.then(|| self.absorb_ccnc_modes_changed(command.get("params"), receiver_audio_generation));
        }
        if kind != "changeModes" { return None; }
        let resources = command.get("params").and_then(|p| p.get("resources")).and_then(Value::as_array);
        if let Some(resources) = resources {
            for r in resources.iter().take(8) {
                let borrow_id = match r.get("borrowID") {
                    None => "absent".to_owned(),
                    Some(Value::String(s)) if s.is_empty() => "empty".to_owned(),
                    Some(Value::String(s)) => format!("text({}B)", s.len()),
                    Some(Value::Int(n)) => format!("number({n})"),
                    _ => "invalid".to_owned(),
                };
                crate::emit_log(&format!("MODES: request id={:?} transfer={:?} priority={:?} take={:?} borrow={:?} unborrow={:?} borrowID={borrow_id}",
                    integer(r,"resourceID"), integer(r,"transferType"), integer(r,"transferPriority"),
                    integer(r,"takeConstraint"), integer(r,"borrowConstraint"), integer(r,"unborrowConstraint")));
            }
        }
        let previous_screen_owned = self.screen_owned();
        let previous_audio_holder = self.resources[1].current;
        let previous_audio_owner = self.resources[1].permanent;
        let previous_audio_request = self.audio_borrow_epoch;
        // #326: a formal Untake authorizes an already requested type 110 even
        // if it beats forceKeyFrame or the SETUP reply. Never infer a grant
        // from a pending setup alone or carry one across an intervening Take.
        let promote = matches!(self.m2pro_video, M2ProVideo::Waiting(_) | M2ProVideo::Handoff(_) | M2ProVideo::Streaming)
            && resources.is_some_and(|entries| {
            let mut screen = entries.iter().filter(|r| resource_id(r) == Some(0));
            screen.next().and_then(|r| integer(r, "transferType")) == Some(2) && screen.next().is_none()
        });
        let previous_transport = self.main_transport_generation();
        let accepted = command.get("params").map(|p| self.change_at(p, received)).unwrap_or_else(|| {
            self.initial_screen_return = None;
            crate::emit_log("MODES: changeModes rejected reason=missing-params");
            false
        });
        // Only a committed receiver main-audio request (including an identical Take) advances this clock.
        if self.audio_borrow_epoch != previous_audio_request {
            receiver_audio_generation.fetch_add(1, std::sync::atomic::Ordering::AcqRel);
        }
        crate::emit_log(&format!("MODES: changeModes accepted={accepted} screen={}/{} audio={}/{}",
            self.resources[0].current, self.resources[0].permanent, self.resources[1].current, self.resources[1].permanent));
        let mut response = vec![("status", Value::int(if accepted { 0 } else { 1 }))];
        if accepted { response.push(("params", self.snapshot())); }
        let body = bplist::encode(&Value::dict(response));
        let audio_requires_claim = accepted && self.resources[1].current == 0 && !self.ccnc_waiting_for_media;
        if accepted {
            // First acknowledge the release as requested, then publish a new local claim. A car
            // Untake must not leave playback permanently muted after the resource is available.
            let before = self.resources[0].clone();
            for (i,r) in self.resources.iter_mut().enumerate() {
                if r.current == 0 && (i == 0 || (self.playback_enabled && !self.ccnc_waiting_for_media)) {
                    r.take_by(1, ANYTIME, ANYTIME, ANYTIME);
                    crate::emit_log(&format!("MODES: reclaimed released local resource={}",i+1));
                }
            }
            self.track_screen_change(&before);
            if promote && before.current == 0 && self.screen_owned() {
                self.m2pro_retained_transport = Some(previous_transport);
                crate::emit_log(&format!("M2PRO: screen Untake received for type 110 transport={previous_transport} grant={}",
                    self.screen_grant_generation));
            }
        }
        self.returned_screen_grant = (accepted && !previous_screen_owned && self.screen_owned()
            && self.audio_borrow_epoch == previous_audio_request && !self.lincoln && !self.m2pro_transport())
            .then_some(self.screen_grant_generation);
        let receiver_audio_take = if accepted && self.playback_enabled {
            match (previous_audio_owner, self.resources[1].permanent) {
                (1, 2) => Some(true),
                (2, 0 | 1) => Some(false),
                _ => None,
            }
        } else { None };
        let audio_returned = accepted && self.playback_enabled && previous_audio_holder == 2 && self.audio_can_send()
            && resources.is_some_and(|entries| entries.iter().any(|entry| {
                resource_id(entry) == Some(1) && matches!(integer(entry, "transferType"), Some(2 | 4))
            }));
        Some(ModeReply { body, receiver_audio_take, audio_returned, audio_requires_claim })
    }

    /// #497: absorb receiver-pushed modesChanged snapshots for hyundai_ccnc only,
    /// validating atomically and preserving active phone call/speech ownership and epochs.
    fn absorb_ccnc_modes_changed(
        &mut self,
        params: Option<&Value>,
        receiver_audio_generation: &std::sync::atomic::AtomicU64,
    ) -> ModeReply {
        let noop = || ModeReply {
            body: Vec::new(),
            receiver_audio_take: None,
            audio_returned: false,
            audio_requires_claim: false,
        };
        let Some(params) = params.filter(|p| p.as_dict().is_some()) else {
            crate::emit_log(&format!("HYUNDAI-CCNC: receiver modesChanged ignored reason=missing-params {}", self.diagnostics()));
            return noop();
        };
        let mut next = self.clone();
        let previous_screen_owned = self.screen_owned();
        let previous_audio_holder = self.resources[1].current;
        let previous_audio_owner = self.resources[1].permanent;
        let mut audio_changed = false;
        let mut resource_changed = false;
        if let Some(rows) = params.get("resources") {
            let Some(rows) = rows.as_array() else {
                crate::emit_log("HYUNDAI-CCNC: receiver modesChanged rejected reason=resources-type");
                return noop();
            };
            if rows.len() > 8 {
                crate::emit_log("HYUNDAI-CCNC: receiver modesChanged rejected reason=resources-limit");
                return noop();
            }
            let mut seen = [false; 2];
            for v in rows {
                let Some(id) = resource_id(v) else {
                    crate::emit_log("HYUNDAI-CCNC: receiver modesChanged rejected reason=resource-id");
                    return noop();
                };
                if seen[id] {
                    crate::emit_log("HYUNDAI-CCNC: receiver modesChanged rejected reason=duplicate-resource");
                    return noop();
                }
                seen[id] = true;
                let Some(entity) = integer(v, "entity").filter(|n| (0..=2).contains(n)) else {
                    crate::emit_log("HYUNDAI-CCNC: receiver modesChanged rejected reason=entity");
                    return noop();
                };
                let permanent = match v.get("permanentEntity") {
                    None => next.resources[id].permanent,
                    Some(_) => match integer(v, "permanentEntity").filter(|n| (1..=2).contains(n)) {
                        Some(p) => p,
                        None => {
                            crate::emit_log("HYUNDAI-CCNC: receiver modesChanged rejected reason=permanent-entity");
                            return noop();
                        }
                    },
                };
                let before = next.resources[id].clone();
                // A camera may borrow an already receiver-owned screen (2/2). A
                // snapshot carries no borrow IDs or release constraints, even
                // when it echoes our own snapshot. Only changeModes can release
                // formal holds. Continue processing unrelated audio/app rows.
                if id == 0 && !before.borrows.is_empty() && !before.snapshot_hold() {
                    continue;
                }
                next.resources[id].current = entity;
                next.resources[id].permanent = permanent;
                if id == 0 && entity == 2 && permanent == 1 {
                    next.resources[id].record_borrow(BorrowId::Snapshot, ANYTIME, None);
                } else if id == 0 || entity == permanent || entity == 0 {
                    next.resources[id].borrows.clear();
                }
                if next.resources[id] != before {
                    resource_changed = true;
                    if id == 0 {
                        next.receiver_screen_requested = true;
                        next.track_screen_change(&before);
                    } else {
                        audio_changed = true;
                        next.receiver_audio_taken = permanent == 2 && entity == 2;
                    }
                }
            }
        }
        if let Some(rows) = params.get("appStates") {
            let Some(rows) = rows.as_array() else {
                crate::emit_log("HYUNDAI-CCNC: receiver modesChanged rejected reason=apps-type");
                return noop();
            };
            if rows.len() > 8 {
                crate::emit_log("HYUNDAI-CCNC: receiver modesChanged rejected reason=apps-limit");
                return noop();
            }
            for v in rows {
                let Some(id @ 1..=3) = integer(v, "appStateID") else {
                    crate::emit_log("HYUNDAI-CCNC: receiver modesChanged rejected reason=app-id");
                    return noop();
                };
                let Some(entity) = integer(v, "entity").filter(|n| (0..=2).contains(n)) else {
                    crate::emit_log("HYUNDAI-CCNC: receiver modesChanged rejected reason=app-entity");
                    return noop();
                };
                match id {
                    1 => {
                        let mode = match v.get("speechMode") {
                            None => None,
                            Some(_) => match integer(v, "speechMode").filter(|m| (-1..=2).contains(m)) {
                                Some(m) => Some(m),
                                None => {
                                    crate::emit_log("HYUNDAI-CCNC: receiver modesChanged rejected reason=speech-mode");
                                    return noop();
                                }
                            },
                        };
                        if entity == 2 && mode != Some(-1) {
                            if next.apps[0] == 1 {
                                crate::emit_log("HYUNDAI-CCNC: receiver modesChanged preserved active phone speech");
                            } else {
                                next.apps[0] = 2;
                                if let Some(m) = mode.filter(|m| matches!(*m, 1 | 2)) { next.speech = m; }
                                else if next.speech == -1 { next.speech = 1; }
                            }
                        } else if (entity == 0 || mode == Some(-1)) && next.apps[0] == 2 {
                            next.apps[0] = 0;
                            next.speech = -1;
                        }
                    }
                    2 => {
                        if entity == 2 {
                            if next.phone_entity() == 1 {
                                crate::emit_log("HYUNDAI-CCNC: receiver modesChanged preserved active phone call");
                            } else {
                                next.set_phone_entity(2);
                            }
                        } else if entity == 0 && next.phone_entity() == 2 {
                            next.set_phone_entity(0);
                        }
                    }
                    3 => {
                        if entity == 2 { next.apps[2] = 2; }
                        else if entity == 0 && next.apps[2] == 2 { next.apps[2] = 0; }
                    }
                    _ => unreachable!(),
                }
            }
        }
        if audio_changed {
            next.audio_borrow_epoch = self.audio_borrow_epoch.wrapping_add(1);
            next.speech_borrow = None;
            receiver_audio_generation.fetch_add(1, std::sync::atomic::Ordering::AcqRel);
        }
        let speech_changed = (self.apps[0], self.speech) != (next.apps[0], next.speech);
        if speech_changed { next.speech_epoch = self.speech_epoch.wrapping_add(1); }
        let nav_changed = self.apps[2] != next.apps[2];
        if nav_changed {
            next.navigation_epoch = self.navigation_epoch.wrapping_add(1);
            next.navigation_receiver_epoch = self.navigation_receiver_epoch.wrapping_add(1);
            next.unconfirmed_navigation = None;
        }
        let phone_changed = self.apps[1] != next.apps[1];
        if resource_changed || speech_changed || phone_changed || nav_changed {
            next.audio_epoch = self.audio_epoch.wrapping_add(1);
        }
        if audio_changed || next.apps != self.apps || next.speech != self.speech {
            next.audio_change_epoch = self.audio_change_epoch.wrapping_add(1);
        }
        next.returned_screen_grant = (!previous_screen_owned && next.screen_owned() && !audio_changed)
            .then_some(next.screen_grant_generation);
        let receiver_audio_take = if self.playback_enabled {
            match (previous_audio_owner, next.resources[1].permanent) {
                (1, 2) => Some(true),
                (2, 0 | 1) => Some(false),
                _ => None,
            }
        } else { None };
        let audio_returned = self.playback_enabled && previous_audio_holder == 2 && next.audio_can_send();
        *self = next;
        crate::emit_log(&format!("HYUNDAI-CCNC: receiver modesChanged applied {}", self.diagnostics()));
        ModeReply { body: Vec::new(), receiver_audio_take, audio_returned, audio_requires_claim: false }
    }
    pub fn request_ui(&mut self) {
        if self.aibox { self.receiver_screen_requested = true; }
        let before=self.resources[0].clone();
        crate::emit_log(&format!("MODES: requestUI before {}", self.diagnostics()));
        // ccNC and AIBox may send requestUI while the camera or parking UI still holds
        // the screen. Wait for the last return, even for interruptible holds.
        let accepted = (!(self.ccnc || self.aibox) || before.borrows.is_empty())
            && self.resources[0].take_by(1, USER_INITIATED, ANYTIME, ANYTIME);
        self.track_screen_change(&before);
        crate::emit_log(&format!("MODES: requestUI local screen claim accepted={accepted} screen={}/{} audio={}/{}; receiver display unconfirmed",
            self.resources[0].current, self.resources[0].permanent, self.resources[1].current, self.resources[1].permanent));
    }

    // #585: only the untouched initial double-NEVER declaration identifies
    // this wait. A new Take, even with identical values, is a live decision.
    pub(crate) fn aibox_waiting_for_ui(&self) -> bool {
        let screen = &self.resources[0];
        self.aibox && self.revision == 0 && !self.receiver_screen_requested &&
            screen.current == 2 && screen.permanent == 2 && screen.borrows.is_empty() &&
            screen.take == NEVER && screen.borrow == NEVER
    }

    pub(crate) fn can_claim_startup_500(&self) -> bool {
        let screen = &self.resources[0];
        self.revision == 0 && !self.receiver_screen_requested &&
            screen.current == 2 && screen.permanent == 2 && screen.take == USER_INITIATED &&
            screen.borrows.is_empty()
    }

    pub(crate) fn claim_startup_500(&mut self) -> bool {
        if !self.can_claim_startup_500() { return false; }
        let before = self.resources[0].clone();
        // Raise only the priority of our initial Take. Let the receiver reclaim
        // or borrow the screen with its usual priority afterwards.
        if !self.resources[0].take_by(1, USER_INITIATED, ANYTIME, ANYTIME) { return false; }
        self.track_screen_change(&before);
        true
    }

    /// #478: only the legacy ANYTIME claim can commit here. The RTSP writer
    /// commits a manual priority-500 claim when the first byte is written.
    pub(crate) fn claim_ccnc_screen(&mut self) -> Option<i64> {
        if self.screen_owned() || self.revision != 0 || self.receiver_screen_requested { return None; }
        if !self.resources[0].borrows.is_empty() { return None; }
        let before = self.resources[0].clone();
        if !self.resources[0].take_by(1, ANYTIME, ANYTIME, ANYTIME) { return None; }
        self.track_screen_change(&before);
        Some(ANYTIME)
    }

    /// Box 0x28cb8 -> 0x7d034 requests screen Take at priority 500 after session start.
    /// A 100-only bootstrap cannot acquire BMW's user-initiated initial screen constraint.
    pub(crate) fn claim_startup_screen(&mut self) -> bool {
        if self.screen_owned() { return false; }
        let before = self.resources[0].clone();
        let accepted = self.resources[0].take_by(1, USER_INITIATED, USER_INITIATED, ANYTIME);
        let changed = self.resources[0] != before;
        self.track_screen_change(&before);
        crate::emit_log(&format!("MODES: box startup screen claim accepted={accepted} changed={changed} {}; receiver display unconfirmed",self.diagnostics()));
        changed
    }

    pub(crate) fn restore_startup_screen(&mut self, previous: &Self, revision: u64) {
        if self.revision == revision {
            let before = self.resources[0].clone();
            self.resources[0] = previous.resources[0].clone();
            self.track_screen_change(&before);
        }
    }


    pub fn can_restore_screen(&self,revision:u64) -> bool { self.screen_grant_generation==revision && self.screen_owned() }
}

fn integer(v: &Value, key: &str) -> Option<i64> { v.get(key).and_then(Value::as_int) }
fn resource_id(v: &Value) -> Option<usize> { match integer(v, "resourceID")? { id @ 1..=2 => Some(id as usize - 1), _ => None } }
fn priority(v: &Value) -> Option<i64> { integer(v, "transferPriority").filter(|n| matches!(*n, ANYTIME | USER_INITIATED)) }
fn constraint(v: &Value, key: &str) -> Option<i64> { integer(v, key).filter(|n| matches!(*n, ANYTIME | USER_INITIATED | NEVER)) }
fn optional_constraint(v: &Value, key: &str) -> Option<i64> { if v.get(key).is_none() { Some(ANYTIME) } else { constraint(v, key) } }
fn release_fields_empty(v: &Value) -> bool { ["transferPriority", "takeConstraint", "borrowConstraint", "unborrowConstraint"].iter().all(|k| v.get(k).is_none()) }

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn emitted_resource_declaration_preserves_unspecified_speech_mode() {
        let body = Modes::initial().declaration();
        let declaration = bplist::parse(&body).unwrap();
        let apps = declaration.get("params").unwrap().get("appStates").unwrap().as_array().unwrap();
        let speech = apps.iter().find(|app| app.get("appStateID").and_then(Value::as_int) == Some(1)).unwrap();
        assert_eq!(speech.get("speechMode").and_then(Value::as_int), Some(-1));
        assert_eq!(body[8] >> 4, 0xd, "old receivers still see root dictionary at byte 8");
    }

    #[test]
    fn audio_resume_obeys_user_constraint_and_never_changes_screen() {
        let mut m = Modes::initial();
        m.resources[1] = Resource::owned(2, USER_INITIATED, ANYTIME);
        assert!(m.audio_claim(false).is_none());
        let screen = m.resources[0].clone();
        let (epoch, claim) = m.audio_claim(true).unwrap();
        assert!(!m.audio_owned()); // Preparing a request must not enable RTP.
        assert!(m.commit_audio_claim(epoch, &claim));
        assert!(m.audio_owned());
        assert_eq!(screen, m.resources[0]);
        m.resources[1] = Resource::owned(2, NEVER, ANYTIME);
        assert!(m.audio_claim(true).is_none());
        m.playback_enabled = false;
        m.resources[1] = Resource::owned(2, ANYTIME, ANYTIME);
        assert!(m.audio_claim(true).is_none());
    }
    #[test]
    fn receiver_reasserting_same_take_invalidates_pending_audio_claim() {
        let mut m = Modes::initial();
        assert!(m.change(&change(2, 1)));
        let (epoch, claim) = m.audio_claim(true).unwrap();
        assert!(m.change(&change(2, 1)));
        assert!(!m.commit_audio_claim(epoch, &claim));
        assert!(!m.audio_owned());
    }
    #[test]
    fn ccnc_release_only_info_does_not_claim_audio_or_change_box_untake() {
        let info = Value::dict(vec![("modes", change(2, 2))]);
        let mut m = Modes::ccnc_initial(&info, true);
        assert!(!m.audio_owned());
        let command = Value::dict(vec![("type", Value::str("changeModes")), ("params", change(2, 2))]);
        let reply = m.response(&command, &Default::default()).unwrap();
        assert!(!reply.audio_requires_claim && !reply.audio_returned && !m.audio_owned());
        assert!(m.audio_claim(true).is_some());
        let mut other = Modes::box_initial();
        assert!(other.response(&command, &Default::default()).unwrap().audio_returned);
        assert!(other.audio_owned());
    }

    #[test]
    fn ccnc_startup_does_not_steal_a_reasserted_screen_take() {
        let mut m = Modes::ccnc_initial(&Value::dict(vec![]), true);
        assert!(m.change(&Value::dict(vec![("resources", Value::array(vec![resource(1,1)]))])));
        assert_eq!(m.claim_ccnc_screen(), None);
        assert!(!m.screen_owned());
        assert!(!m.audio_owned());
    }

    #[test]
    fn ccnc_startup_waits_for_initial_camera_even_when_interruptible() {
        let info = Value::dict(vec![("modes", change(1, 3))]);
        let mut m = Modes::ccnc_initial(&info, true);
        assert_eq!(m.claim_ccnc_screen(), None);
        assert!(!m.claim_startup_500());
        assert!(!m.screen_owned());
        assert!(m.change(&change(1, 4)));
        assert!(m.screen_owned());
    }

    fn resource(id: i64, transfer: i64) -> Value {
        let mut fields = vec![("resourceID", Value::int(id)), ("transferType", Value::int(transfer))];
        if transfer == 1 { fields.extend([("transferPriority", Value::int(500)), ("takeConstraint", Value::int(100)), ("borrowConstraint", Value::int(100))]); }
        if transfer == 3 { fields.extend([("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(100))]); }
        Value::dict(fields)
    }
    fn change(id: i64, transfer: i64) -> Value { Value::dict(vec![("resources", Value::array(vec![resource(id, transfer)]))]) }

    fn named(id: i64, transfer: i64, name: Value) -> Value {
        let mut v = resource(id, transfer);
        if let Value::Dict(fields) = &mut v { fields.push((Value::str("borrowID"), name)); }
        v
    }
    fn held(id: i64, name: Value) -> Value {
        Value::dict(vec![("resourceID", Value::int(id)), ("transferType", Value::int(3)),
            ("transferPriority", Value::int(USER_INITIATED)), ("unborrowConstraint", Value::int(NEVER)),
            ("borrowID", name)])
    }
    fn resources(entries: Vec<Value>) -> Value { Value::dict(vec![("resources", Value::array(entries))]) }

    #[test]
    fn aibox_untake_does_not_release_overlapping_camera_and_parking_holds() {
        let initial = Value::dict(vec![("modes", resources(vec![resource(1, 1)]))]);
        let generation = Default::default();
        let apply = |m: &mut Modes, rows| {
            let cmd = Value::dict(vec![("type", Value::str("changeModes")), ("params", resources(rows))]);
            let ack = m.response(&cmd, &generation).unwrap();
            assert_eq!(integer(&bplist::parse(&ack.body).unwrap(), "status"), Some(0));
        };
        for return_first in [false, true] {
            let mut m = Modes::aibox_initial(&initial, true);
            let mut rows = vec![held(1, Value::int(7)), named(1, 3, Value::int(8))];
            rows.insert(if return_first { 0 } else { 2 }, resource(1, 2));
            apply(&mut m, rows);
            let grant = m.screen_grant_generation();
            for row in [resource(1, 2), named(1, 4, Value::int(9)), named(1, 4, Value::int(7)),
                named(1, 4, Value::int(7)), resource(1, 2)] {
                apply(&mut m, vec![row]);
                m.request_ui();
                assert!(!m.main_video_allowed() && !m.aibox_waiting_for_ui());
                assert_eq!(m.screen_grant_generation(), grant);
            }
            apply(&mut m, vec![named(1, 4, Value::int(8))]);
            assert!(m.main_video_allowed());
        }
        // Keep the original wireless box semantics.
        let mut other = Modes::screen_initial(&initial, true, "box", true);
        apply(&mut other, vec![held(1, Value::int(7)), resource(1, 2)]);
        assert!(other.screen_owned());
    }

    #[test]
    fn borrow_id_retransmission_and_unmatched_return_preserve_both_grants() {
        let mut m = Modes::initial();
        let generation = Default::default();
        let apply = |m: &mut Modes, entries| {
            let command = Value::dict(vec![("type", Value::str("changeModes")), ("params", resources(entries))]);
            let reply = m.response(&command, &generation).unwrap();
            let body = bplist::parse(&reply.body).unwrap();
            assert_eq!(integer(&body, "status"), Some(0));
            assert_eq!(body.get("params"), Some(&m.snapshot()));
            assert_eq!(reply.receiver_audio_take, None);
            reply.audio_returned
        };
        let both = |transfer, id| vec![named(1, transfer, Value::int(id)), named(2, transfer, Value::int(id))];
        assert!(!apply(&mut m, both(3, 10)));
        let stamp = |m: &Modes| (m.screen_generation(), m.screen_grant_generation(), m.call_audio_epochs(),
            generation.load(std::sync::atomic::Ordering::Acquire));
        let before = stamp(&m);
        assert!(!apply(&mut m, both(3, 10)));
        assert!(!apply(&mut m, both(4, 11)));
        assert!(!apply(&mut m, vec![resource(1, 4), resource(2, 4)]));
        assert_eq!(stamp(&m), before);
        assert!(!m.audio_owned() && !m.screen_owned());
        assert!(!apply(&mut m, vec![named(1, 4, Value::int(10))]));
        assert!(m.screen_owned() && !m.audio_owned());
        assert!(apply(&mut m, vec![named(2, 4, Value::int(10))]));
        assert!(!apply(&mut m, both(4, 10)));
        assert!(m.audio_owned());
    }

    #[test]
    fn borrow_id_initial_and_live_constraints_follow_remaining_borrowers() {
        let camera = held(1, Value::str("camera"));
        let info = Value::dict(vec![("modes", resources(vec![camera.clone()]))]);
        let mut m = Modes::from_info(&info, true, false);
        let notice = |transfer| named(1, transfer, Value::str("notice"));
        // A replay with the default constraint cannot loosen the original camera grant.
        assert!(m.change(&resources(vec![named(1, 3, Value::str("camera"))])));
        m.request_ui();
        assert!(!m.screen_owned());
        assert!(m.change(&resources(vec![camera.clone(), notice(3), resource(1, 3)])));
        assert!(m.change(&resources(vec![notice(4), resource(1, 4)])));
        m.request_ui();
        assert!(!m.screen_owned());
        assert!(m.change(&resources(vec![named(1, 4, Value::str("camera"))])));
        assert!(m.screen_owned());

        assert!(m.change(&resources(vec![notice(3), camera])));
        m.request_ui();
        assert!(!m.screen_owned(), "the second borrow forbids a local claim");
        assert!(m.change(&resources(vec![named(1, 4, Value::str("camera"))])));
        assert!(!m.screen_owned(), "notice still owns the temporary screen");
        m.request_ui();
        assert!(m.screen_owned(), "notice allows a user-initiated claim");
    }

    #[test]
    fn borrow_id_reassertion_can_tighten_without_adding_a_second_hold() {
        let mut m = Modes::initial();
        assert!(m.change(&change(1, 1)));
        let both = |transfer| resources((1..=2).map(|id| named(id, transfer, Value::str("parking"))).collect());
        assert!(m.change(&both(3)));
        let claim = m.audio_claim(true).unwrap();
        assert!(m.change(&resources(vec![held(1, Value::str("parking")), held(2, Value::str("parking"))])));
        m.request_ui();
        assert!(!m.screen_owned());
        assert!(!m.commit_audio_claim(claim.0, &claim.1));
        assert!(m.audio_claim(true).is_none());
        assert!(m.change(&both(4)));
        m.request_ui();
        assert!(m.screen_owned() && m.audio_owned());
    }

    #[test]
    fn borrow_id_untake_releases_temporary_holders_without_permanent_take() {
        let mut m = Modes::initial();
        let generation = Default::default();
        let lease = m.phone_screen_lease();
        assert!(m.change(&resources(vec![named(1, 3, Value::str("nav")), named(2, 3, Value::str("nav"))])));
        let release = Value::dict(vec![("type", Value::str("changeModes")),
            ("params", resources(vec![resource(1, 2), resource(2, 2)]))]);
        let reply = m.response(&release, &generation).unwrap();
        assert!(m.screen_owned() && m.audio_owned());
        assert_eq!(m.phone_screen_lease(), lease);
        assert!(reply.audio_returned);
        assert!(!reply.audio_requires_claim);
        assert_eq!(reply.receiver_audio_take, None);
        assert_eq!(bplist::parse(&reply.body).unwrap().get("params"), Some(&m.snapshot()));
        assert!(!m.response(&release, &generation).unwrap().audio_returned);
        assert!(m.change(&resources(vec![named(2, 3, Value::str("nav"))])));
        let take_release = Value::dict(vec![("type", Value::str("changeModes")),
            ("params", resources(vec![resource(2, 1), resource(2, 2)]))]);
        let reply = m.response(&take_release, &generation).unwrap();
        assert!(reply.audio_returned && reply.audio_requires_claim);
        assert!(m.change(&resources(vec![named(1, 3, Value::str("new")), named(1, 4, Value::str("nav"))])));
        assert!(!m.screen_owned());
    }

    fn mgu_initial(profile: &str, desktop: bool, skip_handoff: bool, name: &str) -> Modes {
        let info = Value::dict(vec![("modes", resources(vec![held(1, Value::str(name))]))]);
        let mut m = Modes::from_info(&info, true, true);
        m.configure_initial_screen_return(&info, profile, desktop, skip_handoff);
        m
    }

    #[test]
    fn bmw_initial_return_requires_the_receiver_main_ui_and_only_one_grant() {
        for id in [Value::str("return"), Value::int(7)] {
            let mut m = mgu_initial("bmw_id85", false, false, "");
            m.receiver_request_ui_at(std::time::Instant::now());
            assert!(!m.screen_owned());
            let cmd = Value::dict(vec![("type", Value::str("changeModes")),
                ("params", resources(vec![named(1, 4, id)]))]);
            m.response(&cmd, &Default::default()).unwrap();
            m.request_ui(); // local recovery cannot impersonate a receiver command
            assert!(!m.screen_owned());
            m.receiver_request_ui_at(std::time::Instant::now());
            assert!(m.screen_owned() && m.audio_owned());
            assert_eq!(m.main_transport_generation(), 1);
            m.receiver_request_ui_at(std::time::Instant::now());
            assert_eq!(m.main_transport_generation(), 1);
        }
    }

    #[test]
    fn bmw_audio_and_navigation_do_not_consume_or_extend_screen_return() {
        use std::time::{Duration, Instant};
        for delay in [900, 1001] {
            let mut m = mgu_initial("bmw_id85", false, false, "");
            let at = Instant::now();
            assert!(m.change_at(&resources(vec![named(1, 4, Value::str("return"))]), at));
            let update = at + Duration::from_millis(800);
            assert!(m.change_at(&resources(vec![resource(2, 1)]), update));
            assert!(m.change_at(&Value::dict(vec![("appStates", Value::array(vec![Value::dict(vec![
                ("appStateID", Value::int(3)), ("state", Value::bool(true)),
            ])]))]), update));
            assert!(!m.screen_owned());
            m.receiver_request_ui_at(at + Duration::from_millis(delay));
            assert_eq!(m.screen_owned(), delay <= 1000);
            assert!(!m.audio_owned());
        }
    }

    #[test]
    fn bmw_return_window_uses_receive_order_and_parking_wins_at_deadline() {
        use std::time::{Duration, Instant};
        let cmd = |entry| Value::dict(vec![("type", Value::str("changeModes")), ("params", resources(vec![entry]))]);
        for (parking, delay, expected) in [(None, 1000, true), (None, 1001, false),
            (Some("camera"), 1000, false), (Some(""), 999, false)] {
            let mut m = mgu_initial("bmw_id85", false, false, "");
            let at = Instant::now();
            let ui = at + Duration::from_millis(delay);
            let audio = Default::default();
            m.response_at(&cmd(named(1, 4, Value::str("return"))), &audio, at).unwrap();
            m.receiver_request_ui_at(at - Duration::from_millis(1));
            assert!(!m.screen_owned());
            if let Some(name) = parking {
                m.response_at(&cmd(held(1, Value::str(name))), &audio, ui).unwrap();
            }
            m.receiver_request_ui_at(ui);
            m.receiver_request_ui_at(ui);
            assert_eq!(m.screen_owned(), expected);
            assert_eq!(m.main_transport_generation(), u64::from(expected));
            assert_eq!(m.resources[0].borrows.len(), if parking.is_some() { 2 } else { usize::from(!expected) });
        }
    }

    #[test]
    fn bmw_initial_duplicates_do_not_restart_or_cancel_the_immediate_window() {
        for (second, delay, expected) in [
            (Value::str("1"), 1000, true), (Value::str("1"), 1001, false),
            (Value::int(1), 500, false), (Value::str("2"), 500, false),
        ] {
            let mut m = mgu_initial("bmw_id85", false, false, "");
            let at = Instant::now();
            assert!(m.change_at(&resources(vec![named(1, 4, Value::str("1"))]), at));
            assert!(m.change_at(&resources(vec![named(1, 4, second)]), at + Duration::from_millis(500)));
            m.receiver_request_ui_at(at + Duration::from_millis(delay));
            assert_eq!(m.screen_owned(), expected);
            assert_eq!(m.main_transport_generation(), u64::from(expected));
        }
    }

    #[test]
    fn bmw_home_after_a_short_overlay_or_intervening_phone_link() {
        let at = Instant::now();
        let ms = |n| at + Duration::from_millis(n);
        let phone = Value::dict(vec![("params", Value::dict(vec![("url", Value::str("mobilephone:"))]))]);
        let home = Value::dict(vec![("type", Value::str("requestUI"))]);
        for start in [200, 2000] {
            let mut m = mgu_initial("bmw_id85", false, false, "");
            assert!(m.change_at(&resources(vec![named(1, 4, Value::str("A"))]), at));
            m.receiver_main_ui(&phone, ms(start - 1));
            assert!(!m.screen_owned());
            assert!(m.change_at(&resources(vec![held(1, Value::str("camera"))]), ms(start)));
            m.receiver_main_ui(&home, ms(start + 50));
            assert!(!m.screen_owned());
            assert!(m.change_at(&resources(vec![named(1, 4, Value::str("camera"))]), ms(start + 100)));
            assert!(m.change_at(&resources(vec![named(1, 4, Value::str("A"))]), ms(start + 100)));
            m.receiver_main_ui(&home, ms(start + 100));
            assert!(!m.screen_owned());
            m.receiver_main_ui(&home, ms(start + 101));
            m.receiver_main_ui(&home, ms(start + 102));
            assert!(m.screen_owned());
            assert_eq!(m.main_transport_generation(), 1);
        }
    }

    #[test]
    fn bmw_late_return_cannot_pop_a_reused_camera_id() {
        let at = Instant::now();
        let ms = |n| at + Duration::from_millis(n);
        let release = resources(vec![named(1, 4, Value::str("camera"))]);
        let hold = resources(vec![held(1, Value::str("camera"))]);
        let mut m = mgu_initial("bmw_id85", false, false, "");
        assert!(m.change_at(&release, at));
        assert!(m.change_at(&hold, ms(100)));
        assert!(m.change_at(&release, ms(200)));
        assert!(m.change_at(&hold, ms(300)));
        for received in [200, 300] {
            assert!(m.change_at(&release, ms(received)));
            m.receiver_request_ui_at(ms(350));
            assert_eq!(m.resources[0].borrows.len(), 2);
            assert!(!m.screen_owned());
        }
        assert!(m.change_at(&release, ms(400)));
        m.receiver_main_ui(&Value::dict(vec![
            ("params", Value::dict(vec![])), ("params", Value::dict(vec![("url", Value::str("mobilephone:"))])),
        ]), ms(410));
        assert!(!m.screen_owned());
        m.receiver_request_ui_at(ms(420));
        assert!(m.screen_owned());
        assert_eq!(m.main_transport_generation(), 1);
    }

    #[test]
    fn bmw_delayed_home_request_requires_a_completed_named_cycle_and_fresh_ui() {
        let at = Instant::now();
        let ms = |n| at + Duration::from_millis(n);
        let release = |id| resources(vec![named(1, 4, Value::str(id))]);
        let hold = |id| resources(vec![held(1, Value::str(id))]);
        let mut m = mgu_initial("bmw_id85", false, false, "");
        assert!(m.change_at(&release("A"), at));
        assert!(m.change_at(&release("A"), ms(5)));
        assert!(m.change_at(&hold("camera"), ms(2122)));
        assert!(m.change_at(&hold("park"), ms(2200)));
        assert!(m.change_at(&release("camera"), ms(3000)));
        m.receiver_request_ui_at(ms(3200));
        assert!(!m.screen_owned());
        assert_eq!(m.resources[0].borrows.len(), 2);
        assert!(m.change_at(&release("park"), ms(33933)));
        assert!(m.change_at(&release("park"), ms(33934)));
        assert!(m.change_at(&release("A"), ms(33935)));
        assert!(m.change_at(&release("camera"), ms(33936)));
        m.receiver_request_ui_at(ms(33932)); // delayed event reader
        m.receiver_request_ui_at(ms(33933));
        m.request_ui();
        m.receiver_main_ui(&Value::dict(vec![("params", Value::dict(vec![
            ("url", Value::str("mobilephone:")),
        ]))]), ms(35000));
        assert!(!m.screen_owned());
        assert_eq!(m.main_transport_generation(), 0);
        let home = Value::dict(vec![("type", Value::str("requestUI"))]);
        for n in [42804, 44501, 44844, 45001, 46483] {
            m.receiver_main_ui(&home, ms(n));
            assert!(m.screen_owned() && m.audio_owned());
            assert_eq!(m.main_transport_generation(), 1);
        }
        assert!(m.change_at(&hold("camera"), ms(48000)));
        m.receiver_main_ui(&home, ms(49000));
        assert!(!m.screen_owned());
    }

    #[test]
    fn bmw_delayed_return_has_two_fixed_deadlines_and_cannot_cross_sessions() {
        let at = Instant::now();
        let ms = |n| at + Duration::from_millis(n);
        for (returned, ui, expected) in [
            (34000, 49000, true), (34000, 49001, false),
            (50000, 60000, true), (50000, 60001, false),
        ] {
            let mut m = mgu_initial("bmw_id85", false, false, "");
            let release = resources(vec![named(1, 4, Value::int(7))]);
            assert!(m.change_at(&release, at));
            // Reuse of a startup ID by a real borrow must still go through normal matching.
            assert!(m.change_at(&resources(vec![held(1, Value::int(7))]), ms(2000)));
            assert!(m.change_at(&release, ms(returned)));
            assert!(m.change_at(&release, ms(returned + 9000)));
            m.receiver_request_ui_at(ms(ui));
            assert_eq!(m.screen_owned(), expected);
            let mut next = mgu_initial("bmw_id85", false, false, "");
            next.receiver_request_ui_at(ms(ui));
            assert!(!next.screen_owned());
        }
    }

    #[test]
    fn bmw_delayed_return_never_clears_an_unmatched_or_new_hold() {
        let at = Instant::now();
        for (name, returned) in [("camera", "other"), ("", ""), ("park", "park")] {
            let mut m = mgu_initial("bmw_id85", false, false, "");
            assert!(m.change_at(&resources(vec![named(1, 4, Value::str("A"))]), at));
            assert!(m.change_at(&resources(vec![held(1, Value::str(name))]), at + Duration::from_secs(2)));
            assert!(m.change_at(&resources(vec![named(1, 4, Value::str(returned))]), at + Duration::from_secs(30)));
            if name == "park" {
                assert!(m.change_at(&resources(vec![held(1, Value::str("camera"))]), at + Duration::from_secs(31)));
            }
            m.receiver_request_ui_at(at + Duration::from_secs(40));
            assert!(!m.screen_owned());
            assert_eq!(m.main_transport_generation(), 0);
        }
    }

    #[test]
    fn bmw_initial_return_never_unlocks_other_profiles_or_named_holds() {
        for (profile, desktop, skip, name) in [
            ("bmw_id9", false, false, ""), ("bmw_id6", false, false, ""), ("generic", false, false, ""),
            ("bmw_id85", true, false, ""), ("bmw_id85", false, true, ""), ("bmw_id85", false, false, "park"),
        ] {
            let mut m = mgu_initial(profile, desktop, skip, name);
            assert!(m.change(&resources(vec![named(1, 4, Value::str("other"))])));
            let at = Instant::now();
            let mut immediate = m.clone();
            immediate.receiver_request_ui_at(at);
            assert!(!immediate.screen_owned());
            assert!(m.change_at(&resources(vec![held(1, Value::str("camera"))]), at + Duration::from_secs(2)));
            assert!(m.change_at(&resources(vec![named(1, 4, Value::str("camera"))]), at + Duration::from_secs(34)));
            m.receiver_request_ui_at(at + Duration::from_secs(43));
            assert!(!m.screen_owned());
        }
    }

    #[test]
    fn bmw_stale_or_invalid_return_and_intervening_parking_do_not_grant_screen() {
        for case in 0..5 {
            let mut m = mgu_initial("bmw_id85", false, false, "");
            let release = resources(vec![named(1, 4, Value::str("other"))]);
            if case == 0 { assert!(!m.change(&resources(vec![named(1, 4, Value::bool(false))]))); }
            else if case == 1 { assert!(m.change_at(&release, Instant::now() - Duration::from_secs(2))); }
            else { assert!(m.change(&release)); }
            let received;
            match case {
                2 | 3 => {
                    let name = if case == 2 { "camera" } else { "" };
                    assert!(m.change(&resources(vec![held(1, Value::str(name))])));
                    received = Instant::now();
                    m.receiver_request_ui_at(received);
                    assert!(!m.screen_owned());
                    assert!(m.change(&resources(vec![named(1, 4, Value::str(name))])));
                    assert!(m.change(&release));
                }
                _ => {
                    if case == 4 { assert!(!m.change(&resources(vec![held(1, Value::str("park")), resource(9, 4)]))); }
                    received = Instant::now();
                }
            }
            // A queued copy of the request received during parking is not a fresh home request.
            m.receiver_request_ui_at(received);
            assert!(!m.screen_owned());
            assert!(m.change(&change(1, 4)));
            assert!(m.screen_owned());
        }
    }

    #[test]
    fn borrow_id_empty_string_in_initial_modes_matches_anonymous_unborrow() {
        // Real BMW MGU-81 sends borrowID="" in /info.modes and omits borrowID in UNBORROW (#392).
        let info = Value::dict(vec![("modes", resources(vec![
            held(1, Value::str("")), held(2, Value::bool(false)),
        ]))]);
        let mut m = Modes::from_info(&info, true, false);
        assert!(m.change(&resources(vec![resource(1, 4), resource(2, 4)])));
        assert!(m.screen_owned() && !m.audio_owned());
        assert!(m.change(&resources(vec![resource(2, 2)])));
        assert!(m.screen_owned() && m.audio_owned());
    }

    #[test]
    fn borrow_id_invalid_release_does_not_pop_anonymous_or_partially_commit() {
        let mut m = Modes::initial();
        assert!(m.change(&change(1, 3)));
        assert!(!m.change(&resources(vec![resource(2, 1), named(1, 4, Value::bool(false))])));
        assert!(!m.screen_owned() && m.audio_owned());
        assert!(m.change(&change(1, 4)));
        assert!(m.screen_owned());
    }

    #[test]
    fn only_real_screen_returns_can_coalesce_the_following_ui_snapshot() {
        let apply = |m: &mut Modes, resources| {
            let command = Value::dict(vec![("type", Value::str("changeModes")),
                ("params", Value::dict(vec![("resources", Value::array(resources))]))]);
            m.response(&command, &Default::default()).unwrap()
        };
        let mut modes = Modes::initial();
        for (take, release) in [(1, 2), (3, 4)] {
            apply(&mut modes, vec![resource(1, take)]);
            assert_eq!(modes.returned_screen_grant(), None);
            apply(&mut modes, vec![resource(1, release)]);
            let grant = modes.screen_grant_generation();
            modes.request_ui();
            assert_eq!(modes.returned_screen_grant(), Some(grant));
            apply(&mut modes, vec![resource(1, release)]); // Idle release
            assert_eq!(modes.returned_screen_grant(), None);
        }
        apply(&mut modes, vec![resource(1, 1), resource(2, 1)]);
        let reply = apply(&mut modes, vec![resource(1, 2), resource(2, 2)]);
        assert!(reply.audio_returned);
        assert_eq!(modes.returned_screen_grant(), None);
        modes.set_receiver_profile("lincoln_generic");
        apply(&mut modes, vec![resource(1, 1)]);
        apply(&mut modes, vec![resource(1, 2)]);
        assert_eq!(modes.returned_screen_grant(), None);
    }

    #[test]
    fn only_effective_main_audio_release_marks_a_resume() {
        let mut modes = Modes::initial();
        let generation = Default::default();
        let mut apply = |id, transfer| {
            let command = Value::dict(vec![("type", Value::str("changeModes")), ("params", change(id, transfer))]);
            modes.response(&command, &generation).unwrap().audio_returned
        };
        assert!(!apply(2, 3));
        assert!(!apply(2, 3));
        assert!(!apply(1, 4));
        assert!(!apply(2, 4));
        assert!(apply(2, 4));
        assert!(!apply(2, 4));
        assert!(!apply(2, 1));
        assert!(!apply(1, 2));
        assert!(apply(2, 2));
        assert!(!apply(2, 2));
    }

    #[test]
    fn untake_ack_reports_release_before_local_reclaim() {
        for playback_enabled in [true, false] {
            let mut modes = Modes { playback_enabled, ..Modes::initial() };
            assert!(modes.change(&change(2, 1)));
            let command = Value::dict(vec![("type", Value::str("changeModes")), ("params", change(2, 2))]);
            let reply = modes.response(&command, &Default::default()).unwrap();
            let body = bplist::parse(&reply.body).unwrap();
            let resources = body.get("params").unwrap().get("resources").unwrap().as_array().unwrap();
            assert_eq!(integer(&resources[1], "entity"), Some(0));
            assert_eq!(modes.audio_owned(), playback_enabled);
            assert_eq!(reply.audio_returned, playback_enabled);
        }
    }

    #[test]
    fn redundant_unborrow_preserves_queued_and_inflight_card_play() {
        use crate::audio_resource::PlaybackIntent;
        let mut modes = Modes::initial();
        let generation = Default::default();
        let command = |t| Value::dict(vec![("type", Value::str("changeModes")), ("params", change(2, t))]);
        modes.response(&command(1), &generation).unwrap();
        let play = PlaybackIntent::play(&generation);
        let (epoch, proposal) = modes.audio_claim(true).unwrap();
        let reply = modes.response(&command(4), &generation).unwrap();
        assert_eq!(bplist::parse(&reply.body).unwrap().get("status").and_then(Value::as_int), Some(0));
        assert!(!modes.audio_owned());
        assert!(play.is_current(&generation));
        assert!(modes.commit_audio_claim(epoch, &proposal));

        // Even the first return of a nested borrow changes the outstanding borrow count.
        for transfer in [3, 3, 4, 4, 1, 1] {
            let previous = PlaybackIntent::play(&generation);
            modes.response(&command(transfer), &generation).unwrap();
            assert!(!previous.is_current(&generation), "transfer {transfer}");
        }
    }
    #[test]
    fn media_init_cannot_reclaim_after_live_receiver_take() {
        let mut m = Modes::box_initial();
        assert!(m.audio_claim(false).is_some()); // Deferred startup before any receiver Take.
        assert!(m.change(&change(2, 1)));
        assert!(m.audio_claim(false).is_none());
        let (epoch, claim) = m.audio_claim(true).unwrap();
        assert!(m.change(&change(2, 1)));
        assert!(!m.commit_audio_claim(epoch, &claim));
        assert!(m.audio_claim(false).is_none());
        let (epoch, claim) = m.audio_claim(true).unwrap();
        assert!(m.commit_audio_claim(epoch, &claim));
        assert!(m.audio_owned());
        assert!(m.change(&change(2, 1)));
        assert!(m.change(&change(2, 2)));
        assert!(m.audio_claim(false).is_some());
    }
    #[test]
    fn phone_music_pauses_only_on_committed_permanent_audio_take() {
        fn event(m: &mut Modes, params: Value) -> Option<bool> {
            m.response(&Value::dict(vec![("type", Value::str("changeModes")), ("params", params)]), &Default::default())
                .unwrap().receiver_audio_take
        }
        let mut m = Modes::initial();
        assert_eq!(event(&mut m, change(1, 1)), None);
        assert_eq!(event(&mut m, change(2, 3)), None);
        assert_eq!(event(&mut m, change(2, 4)), None);
        let rejected = Value::dict(vec![("resources", Value::array(vec![resource(2,1), resource(9,1)]))]);
        assert_eq!(event(&mut m, rejected), None);
        assert_eq!(event(&mut m, change(2, 3)), None);
        assert_eq!(event(&mut m, change(2, 1)), Some(true)); // Borrow upgraded to Take.
        m.request_ui();
        assert!(!m.audio_owned());
        assert_eq!(event(&mut m, change(2, 1)), None);
        assert_eq!(event(&mut m, change(2, 2)), Some(false));
        assert_eq!(event(&mut m, change(2, 1)), Some(true));
    }
    fn info_audio(constraint: i64, borrowed: bool) -> Value {
        Value::dict(vec![("modes", Value::dict(vec![
            ("initialPermanentEntity", Value::array(vec![Value::dict(vec![
                ("resourceID", Value::int(2)), ("permanentEntity", Value::int(if borrowed { 1 } else { 2 })),
                ("takeConstraint", Value::int(constraint)), ("borrowConstraint", Value::int(100)),
            ])])),
            ("resources", Value::array(if borrowed { vec![Value::dict(vec![
                ("resourceID", Value::int(2)), ("transferType", Value::int(3)), ("unborrowConstraint", Value::int(constraint)),
            ])] } else { vec![] })),
        ]))])
    }
    #[test]
    fn initial_resource_snapshot_preserves_constraints_and_app_states_on_both_bootstraps() {
        let owner = |id, take| Value::dict(vec![("resourceID", Value::int(id)), ("permanentEntity", Value::int(2)),
            ("entity", Value::int(2)), ("takeConstraint", Value::int(take)), ("borrowConstraint", Value::int(NEVER))]);
        let params = Value::dict(vec![
            ("resources", Value::array(vec![owner(1, USER_INITIATED), owner(2, NEVER)])),
            ("appStates", Value::array(vec![Value::dict(vec![("appStateID", Value::int(3)), ("state", Value::bool(true))])])),
        ]);
        let info = Value::dict(vec![("modes", params.clone())]);
        for mut modes in [Modes::from_info(&info, true, false), Modes::id9_initial(&info, true, "test")] {
            assert_eq!(modes.resources[0], Resource::owned(2, USER_INITIATED, NEVER));
            assert_eq!(modes.resources[1], Resource::owned(2, NEVER, NEVER));
            assert_eq!(modes.apps[2], 2);
            modes.request_ui();
            assert!(modes.screen_owned());
            assert!(!modes.audio_owned());
            let before = modes.snapshot();
            assert!(!modes.change(&params), "live changeModes must require transferType");
            assert_eq!(modes.snapshot(), before);
        }
    }

    #[test]
    fn initial_resource_snapshot_merges_only_consistent_bases_before_temporary_borrows() {
        let base = Value::dict(vec![("resourceID", Value::int(1)), ("permanentEntity", Value::int(2)),
            ("takeConstraint", Value::int(NEVER))]);
        let snapshot = Value::dict(vec![("resourceID", Value::int(1)), ("permanentEntity", Value::int(2)),
            ("borrowConstraint", Value::int(USER_INITIATED))]);
        for rows in [vec![snapshot.clone(), camera_borrow(NEVER)], vec![camera_borrow(NEVER), snapshot]] {
            let params = Value::dict(vec![("initialPermanentEntity", Value::array(vec![base.clone()])),
                ("resources", Value::array(rows))]);
            let (modes, fields) = Modes::read_initial(&params).unwrap();
            assert_eq!(fields.defaults(), "none");
            assert_eq!(modes.resources[0].take, NEVER);
            assert_eq!(modes.resources[0].borrow, USER_INITIATED);
            assert_eq!(modes.resources[0].borrows.len(), 1);
        }
    }

    #[test]
    fn initial_resource_snapshot_rejects_conflicts_and_malformed_transfers() {
        let base = Value::dict(vec![("resourceID", Value::int(1)), ("permanentEntity", Value::int(2)),
            ("takeConstraint", Value::int(NEVER))]);
        for extra in [
            ("entity", Value::int(1)), ("permanentEntity", Value::int(1)), ("takeConstraint", Value::int(ANYTIME)),
            ("transferType", Value::str("1")), ("transferType", Value::Null), ("unborrowConstraint", Value::int(100)),
            ("borrowID", Value::str("old")), ("borrowConstraint", Value::int(999)),
        ] {
            let mut fields = vec![("resourceID", Value::int(1))];
            if extra.0 != "permanentEntity" { fields.push(("permanentEntity", Value::int(2))); }
            fields.push(extra);
            let params = Value::dict(vec![("initialPermanentEntity", Value::array(vec![base.clone()])),
                ("resources", Value::array(vec![Value::dict(fields)]))]);
            assert!(Modes::read_initial(&params).is_none(), "{params:?}");
        }
    }

    #[test] fn screen_grant_revision_survives_audio_updates_and_repeated_ui() {
        let mut modes=Modes::initial();modes.request_ui();let revision=modes.screen_grant_generation();
        assert!(modes.change(&change(2,3)));assert!(!modes.audio_owned());
        assert!(modes.can_restore_screen(revision));
        modes.request_ui();assert_eq!(modes.screen_grant_generation(),revision);
        assert!(modes.change(&change(1,3)));assert!(!modes.can_restore_screen(revision));
        modes.request_ui();assert!(modes.screen_owned());
        assert!(!modes.can_restore_screen(revision));
    }
    #[test]
    fn mgu_phone_context_then_protected_borrow_and_take_is_not_a_screen_return() {
        let mut m = Modes::initial();
        m.request_ui();
        let grant = m.screen_grant_generation();
        let phone = m.phone_entity();
        let context = Value::dict(vec![
            ("type", Value::str("changeUIContext")),
            ("params", Value::dict(vec![("url", Value::str("mobilephone:"))])),
        ]);
        let generation = Default::default();
        assert!(m.response(&context, &generation).is_none());
        assert!(m.can_restore_screen(grant));
        assert!(m.change(&resources(vec![held(1, Value::str("A"))])));
        assert!(m.response(&context, &generation).is_none());
        assert!(!m.screen_owned());
        assert!(!m.can_restore_screen(grant));
        assert!(m.change(&resources(vec![Value::dict(vec![
            ("resourceID", Value::int(1)), ("transferType", Value::int(1)),
            ("transferPriority", Value::int(500)), ("takeConstraint", Value::int(500)),
            ("borrowConstraint", Value::int(100)),
        ])])));
        assert_eq!(m.resources[0].permanent, 2);
        assert!(!m.screen_owned());
        assert!(m.resources[0].borrows.is_empty());
        assert_eq!(m.phone_entity(), phone);
    }

    #[test] fn ui_never_overrides_uninterruptible_screen_borrow() {
        let mut modes=Modes::initial();
        assert!(modes.change(&Value::dict(vec![("resources",Value::array(vec![Value::dict(vec![
            ("resourceID",Value::int(1)),("transferType",Value::int(3)),
            ("transferPriority",Value::int(500)),("unborrowConstraint",Value::int(1000)),
        ])]))])));
        let revision=modes.screen_generation();modes.request_ui();
        assert!(!modes.screen_owned());assert_eq!(modes.screen_generation(),revision);
    }

    #[test]
    fn wireless_box_preserves_receiver_audio_until_media_and_obeys_take() {
        let info = info_audio(USER_INITIATED, false);
        assert!(Modes::id9_initial(&info, true, "ID9").audio_owned());
        let mut m = Modes::screen_initial(&info, true, "Box", true);
        assert!(!m.audio_owned());
        assert!(m.audio_claim(false).is_none());
        assert!(m.box_media_allowed(false));
        let (epoch, claim) = m.audio_claim(true).unwrap();
        assert!(m.commit_audio_claim(epoch, &claim));
        assert!(m.audio_owned());
        let take = Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
            ("resourceID", Value::int(2)), ("transferType", Value::int(1)),
            ("transferPriority", Value::int(500)), ("takeConstraint", Value::int(500)),
            ("borrowConstraint", Value::int(100))])]))]);
        assert!(m.change(&take));
        assert!(!m.box_media_allowed(false));
        assert!(m.box_media_allowed(true));
        assert!(Modes::screen_initial(&info_audio(NEVER, false), true, "Box", true).audio_claim(true).is_none());
        assert!(!Modes::screen_initial(&info_audio(ANYTIME, true), true, "Box", true).box_media_allowed(true));
        let missing = Value::dict(vec![("modes", Value::dict(vec![]))]);
        assert!(!Modes::screen_initial(&missing, true, "Box", true).audio_owned());
    }

    #[test] fn deferred_audio_preserves_constraints_and_later_playback_claims() {
        let empty=Value::dict(vec![]);
        assert!(Modes::from_info(&empty,true,false).audio_owned());
        let deferred=Modes::from_info_with_audio_policy(&empty,true,false,true);
        assert!(deferred.screen_owned());assert!(!deferred.audio_owned());
        assert!(deferred.audio_claim(false).is_some());
        let never=Modes::from_info_with_audio_policy(&info_audio(1000,false),true,false,true);
        assert!(!never.audio_owned());assert!(never.audio_claim(true).is_none());
        let disabled=Modes::from_info_with_audio_policy(&empty,false,false,true);
        assert!(disabled.audio_claim(true).is_none());
    }

    #[test] fn info_initial_release_preserves_owner_and_constraints() {
        let mut info = info_audio(1000, false);
        if let Value::Dict(ref mut dict) = info { if let Value::Dict(ref mut modes) = dict[0].1 {
            let resources = modes.iter_mut().find(|(k,_)| k.as_str() == Some("resources")).unwrap();
            resources.1 = Value::array(vec![resource(2,2)]);
        } }
        let modes = Modes::from_info(&info, true, true);
        assert!(!modes.audio_owned()); assert!(modes.screen_owned());
        assert_eq!(modes.resources[1].take, NEVER);
        assert!(Modes::from_info(&info_audio(500, false), true, true).audio_owned());
        assert!(!Modes::from_info(&info_audio(1000, true), true, true).audio_owned());
    }
    #[test] fn initial_default_speech_enum_does_not_discard_resource_constraints() {
        let mut info=info_audio(1000,false);
        if let Value::Dict(ref mut dict)=info { if let Value::Dict(ref mut modes)=dict[0].1 {
            modes.push((Value::str("appStates"),Value::array(vec![Value::dict(vec![
                ("appStateID",Value::int(1)),("speechMode",Value::int(0)),
            ])])));
        } }
        let modes=Modes::from_info(&info,true,true);
        assert!(!modes.audio_owned()); assert_eq!((modes.apps[0], modes.speech), (0, -1));
    }

    fn camera_borrow(unborrow: i64) -> Value {
        Value::dict(vec![("resourceID", Value::int(1)), ("transferType", Value::int(3)),
            ("transferPriority", Value::int(USER_INITIATED)), ("unborrowConstraint", Value::int(unborrow))])
    }

    #[test]
    fn camera_borrow_after_receiver_take_updates_one_lease_and_returns_success() {
        let mut modes = Modes::initial();
        let take = Value::dict(vec![("resourceID", Value::int(1)), ("transferType", Value::int(1)),
            ("transferPriority", Value::int(USER_INITIATED)), ("takeConstraint", Value::int(USER_INITIATED)),
            ("borrowConstraint", Value::int(ANYTIME))]);
        assert!(modes.change(&Value::dict(vec![("resources", Value::array(vec![take]))])));
        let grant = modes.screen_grant_generation();
        let snapshot = modes.snapshot();
        for constraint in [ANYTIME, NEVER, NEVER] {
            let params = Value::dict(vec![("resources", Value::array(vec![camera_borrow(constraint)]))]);
            let command = Value::dict(vec![("type", Value::str("changeModes")), ("params", params)]);
            let reply = modes.response(&command, &Default::default()).unwrap();
            let body = bplist::parse(&reply.body).unwrap();
            assert_eq!(integer(&body, "status"), Some(0));
            assert_eq!(body.get("params"), Some(&snapshot));
            assert_eq!(modes.resources[0].borrows.len(), 1);
            assert_eq!(modes.resources[0].unborrow_constraint(), constraint);
        }
        modes.request_ui();
        assert!(!modes.claim_startup_screen());
        assert_eq!(modes.snapshot(), snapshot);
        assert!(modes.change(&change(1, 4)));
        assert_eq!(modes.resources[0].borrows.len(), 0);
        assert_eq!(modes.resources[0].unborrow_constraint(), ANYTIME);
        assert_eq!(modes.snapshot(), snapshot);
        assert_eq!(modes.screen_grant_generation(), grant);
        modes.request_ui();
        assert!(modes.screen_owned());
    }

    #[test]
    fn smart_dhu_initial_borrow_blocks_even_a_user_priority_claim() {
        let screen = Value::dict(vec![("resourceID", Value::int(1)), ("permanentEntity", Value::int(2)),
            ("takeConstraint", Value::int(USER_INITIATED)), ("borrowConstraint", Value::int(ANYTIME))]);
        let info = Value::dict(vec![("modes", Value::dict(vec![
            ("initialPermanentEntity", Value::array(vec![screen])),
            ("resources", Value::array(vec![camera_borrow(ANYTIME)])),
        ]))]);
        let mut m = Modes::from_info(&info, true, false);
        assert!(!m.claim_startup_500());
        assert!(!m.screen_owned());
        assert!(m.audio_owned());
    }

    #[test]
    fn initial_camera_borrow_respects_both_permanent_and_temporary_constraints() {
        for (take, unborrow) in [(USER_INITIATED, NEVER), (NEVER, ANYTIME)] {
            let owner = Value::dict(vec![("resourceID", Value::int(1)), ("permanentEntity", Value::int(2)),
                ("takeConstraint", Value::int(take))]);
            let info = Value::dict(vec![("modes", Value::dict(vec![
                ("initialPermanentEntity", Value::array(vec![owner])),
                ("resources", Value::array(vec![camera_borrow(unborrow)])),
            ]))]);
            let mut modes = Modes::from_info(&info, true, true);
            assert_eq!(modes.resources[0].borrows.len(), 1);
            modes.request_ui();
            assert!(!modes.screen_owned());
            assert!(modes.change(&change(1, 4)));
            modes.request_ui();
            assert_eq!(modes.screen_owned(), take == USER_INITIATED);
        }
    }

    #[test] fn borrowing_screen_preserves_permanent_owner_and_audio() {
        let mut m = Modes::initial();
        assert!(m.change(&change(1,3))); assert!(!m.screen_owned()); assert!(m.audio_owned());
        assert!(m.change(&change(1,3))); assert!(m.change(&change(1,4))); assert!(!m.screen_owned());
        assert!(m.change(&change(1,4))); assert!(m.screen_owned());
        assert!(m.change(&change(2,1))); assert!(!m.audio_owned());
        assert!(m.change(&change(2,2))); assert_eq!(m.resources[1].permanent,0);
        m.request_ui(); assert!(m.screen_owned()); assert!(!m.audio_owned());
    }
    #[test] fn request_ui_respects_receiver_constraints_and_can_recover_screen() {
        let mut m = Modes::initial(); assert!(m.change(&change(1,1))); assert!(!m.screen_owned());
        m.request_ui(); assert!(m.screen_owned());
        let mut request = resource(1,3);
        if let Value::Dict(ref mut fields) = request { fields.retain(|(k,_)| k.as_str() != Some("unborrowConstraint")); fields.push((Value::str("unborrowConstraint"),Value::int(1000))); }
        assert!(m.change(&Value::dict(vec![("resources", Value::array(vec![request]))])));
        m.request_ui(); assert!(!m.screen_owned());
    }
    #[test] fn audio_release_is_acknowledged_then_local_playback_can_resume() {
        let mut m=Modes::initial(); assert!(m.change(&change(2,1)));
        let command=Value::dict(vec![("type",Value::str("changeModes")),("params",change(2,2))]);
        let reply=bplist::parse(&m.response(&command, &Default::default()).unwrap().body).unwrap();
        let audio=&reply.get("params").unwrap().get("resources").unwrap().as_array().unwrap()[1];
        assert_eq!(audio.get("entity").and_then(Value::as_int),Some(0));
        assert!(m.audio_owned()); // Subsequent modesChanged reports the local claim.
        let mut disabled=Modes::from_info(&info_audio(100,false),false,true);
        disabled.response(&command, &Default::default()); assert!(!disabled.audio_owned());
    }

    #[test] fn rejected_changes_are_atomic_and_have_no_success_snapshot() {
        let mut m = Modes::initial(); let before = m.snapshot();
        let bad = Value::dict(vec![("resources",Value::array(vec![resource(1,3),resource(7,1)]))]);
        assert!(!m.change(&bad)); assert_eq!(before,m.snapshot());
        let malformed_take = Value::dict(vec![("resources",Value::array(vec![Value::dict(vec![("resourceID",Value::int(2)),("transferType",Value::int(1))])]))]);
        let response = m.response(&Value::dict(vec![("type",Value::str("changeModes")),("params",malformed_take)]), &Default::default()).unwrap();
        let parsed = bplist::parse(&response.body).unwrap(); assert_eq!(parsed.get("status").and_then(Value::as_int),Some(1)); assert!(parsed.get("params").is_none());
        assert_eq!(before,m.snapshot());
    }

    #[test]
    fn ccnc_snapshot_cannot_release_camera_or_parking_even_when_receiver_already_owned_screen() {
        for receiver_owner in [true, false] {
            let mut m = Modes::ccnc_initial(&Value::dict(vec![]), true);
            if receiver_owner { assert!(m.change(&change(1, 1))); }
            else { assert!(m.claim_ccnc_screen().is_some()); }
            assert!(m.change(&resources(vec![camera_borrow(NEVER), held(1, Value::str("park"))])));
            let before = m.resources[0].clone();
            let audio_gen = Default::default();
            let echo = Value::dict(vec![("type", Value::str("modesChanged")), ("params", m.snapshot())]);
            m.response(&echo, &audio_gen).unwrap();
            assert_eq!(m.resources[0], before);
            let stale = Value::dict(vec![("type", Value::str("modesChanged")), ("params", resources(vec![
                Value::dict(vec![("resourceID", Value::int(1)), ("entity", Value::int(1)), ("permanentEntity", Value::int(1))]),
                Value::dict(vec![("resourceID", Value::int(2)), ("entity", Value::int(1)), ("permanentEntity", Value::int(1))]),
            ]))]);
            m.response(&stale, &audio_gen).unwrap();
            assert!(m.audio_owned());
            assert_eq!(m.resources[0], before);
            m.receiver_request_ui_at(std::time::Instant::now());
            assert!(!m.screen_owned());
            assert!(m.change(&change(1, 4)));
            m.request_ui();
            assert!(!m.screen_owned());
            assert!(m.change(&resources(vec![named(1, 4, Value::str("park"))])));
            m.request_ui();
            assert!(m.screen_owned());
        }
    }

    #[test]
    fn ccnc_parking_requires_a_live_stream_and_the_final_matching_return() {
        for camera_first in [true, false] {
            let mut m = Modes::ccnc_initial(&Value::dict(vec![]), true);
            assert!(m.claim_ccnc_screen().is_some());
            assert!(m.change(&resources(vec![camera_borrow(NEVER)])));
            assert!(m.change(&change(1, 4)));
            assert!(m.main_video_allowed(), "startup must remain a normal first SETUP");
            m.ccnc_video_installed();
            assert!(m.change(&resources(vec![camera_borrow(NEVER), held(1, Value::str("park"))])));
            assert!(m.change(&resources(vec![named(1, 4, Value::str("wrong"))])));
            let park = named(1, 4, Value::str("park"));
            let camera = resource(1, 4);
            let [first, last] = if camera_first { [camera, park] } else { [park, camera] };
            assert!(m.change(&resources(vec![first])));
            assert!(!m.screen_owned());
            assert!(m.ccnc_return().is_none());
            assert!(m.change(&resources(vec![last.clone()])));
            let pending = m.ccnc_return().unwrap();
            assert!(m.screen_owned() && !m.main_video_allowed());
            assert!(m.change(&resources(vec![last])));
            m.request_ui();
            assert_eq!(m.ccnc_return(), Some(pending));
            assert!(!m.main_video_allowed());
            m.ccnc_video_installed();
            assert!(m.main_video_allowed());
            assert!(m.ccnc_return().is_none());
        }
    }

    #[test]
    fn ccnc_surround_view_waits_for_exact_return_and_does_not_rearm_on_duplicate() {
        let name = "test-view-01"; // Same wire shape as #608, not a known literal.
        let mut m = Modes::ccnc_initial(&Value::dict(vec![]), true);
        assert!(m.claim_ccnc_screen().is_some());
        m.ccnc_video_installed();
        let borrow = |id: &str| {
            let mut row = camera_borrow(USER_INITIATED);
            if let Value::Dict(fields) = &mut row { fields.push((Value::str("borrowID"), Value::str(id))); }
            resources(vec![row])
        };
        let release = |id: &str| resources(vec![named(1, 4, Value::str(id))]);
        assert!(m.change(&borrow("ordinary")));
        assert!(m.change(&release("ordinary")));
        assert!(m.ccnc_return().is_none());
        assert!(m.change(&borrow(name)));
        assert!(m.change(&release("test-view-02")));
        assert!(!m.screen_owned() && m.ccnc_return().is_none());
        assert!(m.change(&release(name)));
        let pending = m.ccnc_return().unwrap();
        assert!(!m.main_video_allowed());
        assert!(m.change(&release(name)));
        assert_eq!(m.ccnc_return(), Some(pending));
        assert!(m.change(&borrow(name)));
        assert!(m.ccnc_return().is_none());
        assert!(m.change(&release(name)));
        assert_ne!(m.ccnc_return().unwrap().0, pending.0);

        let mut other = Modes::initial();
        other.ccnc_video_installed();
        assert!(other.change(&borrow(name)));
        assert!(other.change(&release(name)));
        assert!(other.ccnc_return().is_none());
    }

    #[test]
    fn ccnc_queued_return_cannot_release_a_new_cycle_with_the_same_id() {
        let mut m = Modes::ccnc_initial(&Value::dict(vec![]), true);
        assert!(m.claim_ccnc_screen().is_some());
        m.ccnc_video_installed();
        let t = Instant::now();
        let at = |ms| t + Duration::from_millis(ms);
        let id = Value::str("test-view-01");
        let borrow = resources(vec![held(1, id.clone())]);
        let release = resources(vec![named(1, 4, id.clone())]);
        assert!(m.change_at(&borrow, at(0)));
        assert!(m.change_at(&release, at(1)));
        let old = m.ccnc_return().unwrap().0;
        assert!(m.change_at(&borrow, at(3)));
        assert!(m.change_at(&release, at(2))); // queued on the other RTSP reader
        let revision = m.screen_generation();
        assert!(m.change_at(&borrow, at(5))); // reassertion overtakes another queued release
        assert_eq!(m.screen_generation(), revision);
        assert!(m.change_at(&release, at(4)));
        let mut ambiguous = named(1, 4, id);
        if let Value::Dict(fields) = &mut ambiguous {
            fields.push((Value::str("borrowID"), Value::str("other")));
        }
        assert!(!m.change_at(&resources(vec![ambiguous]), at(6)));
        m.request_ui();
        assert!(!m.screen_owned() && !m.can_write_main(old) && m.ccnc_return().is_none());
        assert!(m.change_at(&release, at(7)));
        let pending = m.ccnc_return().unwrap();
        assert_ne!(old, pending.0);
        assert!(m.change_at(&release, at(8)));
        assert_eq!(m.ccnc_return(), Some(pending));
    }

    #[test]
    fn ccnc_surround_view_untake_cannot_pop_overlapping_holds() {
        for take in [false, true] {
            let mut m = Modes::ccnc_initial(&Value::dict(vec![]), true);
            assert!(m.claim_ccnc_screen().is_some());
            m.ccnc_video_installed();
            let mut view = camera_borrow(USER_INITIATED);
            if let Value::Dict(fields) = &mut view {
                fields.push((Value::str("borrowID"), Value::str("test-view-01")));
            }
            let apply = |m: &mut Modes, row| {
                let cmd = Value::dict(vec![("type", Value::str("changeModes")), ("params", resources(vec![row]))]);
                let ack = m.response(&cmd, &Default::default()).unwrap();
                assert_eq!(integer(&bplist::parse(&ack.body).unwrap(), "status"), Some(0));
            };
            apply(&mut m, view.clone());
            apply(&mut m, view);
            apply(&mut m, held(1, Value::str("park")));
            if take { apply(&mut m, resource(1, 1)); }
            for row in [resource(1, 2), named(1, 4, Value::str("test-view-01")), resource(1, 2)] {
                apply(&mut m, row);
                m.request_ui();
                assert!(!m.screen_owned() && m.ccnc_return().is_none());
            }
            apply(&mut m, named(1, 4, Value::str("park")));
            assert!(m.screen_owned() && m.ccnc_return().is_some() && !m.main_video_allowed());
        }
    }

    #[test]
    fn ccnc_take_and_other_profiles_do_not_arm_parking_rebuild() {
        let mut m = Modes::ccnc_initial(&Value::dict(vec![]), true);
        assert!(m.claim_ccnc_screen().is_some());
        m.ccnc_video_installed();
        assert!(m.change(&change(1, 1)));
        assert!(m.change(&change(1, 2)));
        m.request_ui();
        assert!(m.main_video_allowed());
        assert!(m.ccnc_return().is_none());

        let mut other = Modes::initial();
        other.ccnc_video_installed();
        assert!(other.change(&resources(vec![camera_borrow(NEVER)])));
        assert!(other.change(&change(1, 4)));
        assert!(other.main_video_allowed());
        assert!(other.ccnc_return().is_none());
    }

    #[test]
    fn ccnc_ui_waits_for_both_interruptible_holds_in_either_return_order() {
        for receiver_owner in [true, false] {
            for camera_first in [true, false] {
                let mut m = Modes::ccnc_initial(&Value::dict(vec![]), true);
                if !receiver_owner { assert!(m.claim_ccnc_screen().is_some()); }
                let parking = |transfer| named(1, transfer, Value::str("park"));
                assert!(m.change(&resources(vec![camera_borrow(USER_INITIATED), parking(3)])));
                let grant = m.screen_grant_generation();
                let returns = if camera_first { [resource(1, 4), parking(4)] } else { [parking(4), resource(1, 4)] };
                for release in returns {
                    let before = m.resources[0].clone();
                    m.receiver_request_ui_at(std::time::Instant::now());
                    m.request_ui();
                    assert_eq!(m.resources[0], before);
                    assert_eq!(m.screen_grant_generation(), grant);
                    assert!(m.change(&resources(vec![release])));
                }
                assert_eq!(m.screen_owned(), !receiver_owner);
                m.request_ui();
                assert!(m.screen_owned());
            }
        }
    }

    #[test]
    fn ccnc_inferred_borrow_returns_by_snapshot_or_release_without_stacking_a_formal_hold() {
        for release in 0..3 {
            let mut m = Modes::ccnc_initial(&Value::dict(vec![]), true);
            let snapshot = |entity| Value::dict(vec![("type", Value::str("modesChanged")), ("params", resources(vec![
                Value::dict(vec![("resourceID", Value::int(1)), ("entity", Value::int(entity)), ("permanentEntity", Value::int(1))]),
            ]))]);
            m.response(&snapshot(2), &Default::default()).unwrap();
            m.receiver_request_ui_at(std::time::Instant::now());
            assert!(m.resources[0].snapshot_hold());
            match release {
                0 => { m.response(&snapshot(1), &Default::default()).unwrap(); }
                1 => assert!(m.change(&change(1, 4))),
                _ => {
                    assert!(m.change(&resources(vec![held(1, Value::str("camera"))])));
                    m.response(&snapshot(1), &Default::default()).unwrap();
                    assert!(!m.screen_owned());
                    assert!(m.change(&resources(vec![named(1, 4, Value::str("camera"))])));
                }
            }
            assert!(m.screen_owned() && m.resources[0].borrows.is_empty());
        }
    }

    #[test]
    fn ccnc_absorbs_receiver_modes_changed_and_protects_other_profiles_and_active_call() {
        let take_screen = Value::dict(vec![
            ("type", Value::str("modesChanged")),
            ("params", Value::dict(vec![
                ("resources", Value::array(vec![
                    Value::dict(vec![("resourceID", Value::int(1)), ("entity", Value::int(2)), ("permanentEntity", Value::int(1))]),
                    Value::dict(vec![("resourceID", Value::int(2)), ("entity", Value::int(1)), ("permanentEntity", Value::int(1))]),
                ])),
                ("appStates", Value::array(vec![
                    Value::dict(vec![("appStateID", Value::int(2)), ("entity", Value::int(2))]),
                ])),
            ])),
        ]);
        // Non-ccNC profiles ignore inbound modesChanged completely.
        for mut other in [Modes::initial(), Modes::box_initial()] {
            let before = other.snapshot();
            assert!(other.response(&take_screen, &Default::default()).is_none());
            assert_eq!(before, other.snapshot());
        }

        // ccNC absorbs screen borrow + audio grant, bumps receiver_audio_generation, and preserves an active phone call.
        let mut ccnc = Modes::ccnc_initial(&Value::dict(vec![]), true);
        ccnc.claim_ccnc_screen();
        assert!(ccnc.screen_owned());
        ccnc.set_phone_entity(1);
        let audio_gen = std::sync::atomic::AtomicU64::new(0);
        let reply = ccnc.response(&take_screen, &audio_gen).unwrap();
        assert!(reply.body.is_empty());
        assert!(!ccnc.screen_owned());
        assert!(ccnc.phone_screen_lease().is_some());
        assert!(ccnc.audio_owned());
        assert!(reply.audio_returned);
        assert_eq!(reply.receiver_audio_take, Some(false));
        assert_eq!(audio_gen.load(std::sync::atomic::Ordering::Acquire), 1);
        assert_eq!(ccnc.phone_entity(), 1, "active phone call must not be clobbered by receiver modesChanged");

        // Malformed modesChanged is rejected atomically without mutating state.
        let before = ccnc.snapshot();
        let bad = Value::dict(vec![
            ("type", Value::str("modesChanged")),
            ("params", Value::dict(vec![("resources", Value::array(vec![
                Value::dict(vec![("resourceID", Value::int(1)), ("entity", Value::int(1))]),
                Value::dict(vec![("resourceID", Value::int(9)), ("entity", Value::int(1))]),
            ]))])),
        ]);
        let bad_reply = ccnc.response(&bad, &audio_gen).unwrap();
        assert!(bad_reply.body.is_empty());
        assert_eq!(before, ccnc.snapshot());

        // speechMode=-1 with entity=2 must never produce invalid (apps[0]=2, speech=-1),
        // and an active phone speech lease (apps[0]=1) must be preserved.
        let mut speech_ccnc = Modes::ccnc_initial(&Value::dict(vec![]), true);
        let none_speech = Value::dict(vec![
            ("type", Value::str("modesChanged")),
            ("params", Value::dict(vec![("appStates", Value::array(vec![
                Value::dict(vec![("appStateID", Value::int(1)), ("entity", Value::int(2)), ("speechMode", Value::int(-1))]),
            ]))])),
        ]);
        assert!(speech_ccnc.response(&none_speech, &audio_gen).is_some());
        assert_eq!((speech_ccnc.apps[0], speech_ccnc.speech), (0, -1));

        let (begin, _lease) = speech_ccnc.speech_begin(true).unwrap();
        assert!(speech_ccnc.commit_aux(&begin));
        assert_eq!((speech_ccnc.apps[0], speech_ccnc.speech), (1, 1));
        let car_speech = Value::dict(vec![
            ("type", Value::str("modesChanged")),
            ("params", Value::dict(vec![("appStates", Value::array(vec![
                Value::dict(vec![("appStateID", Value::int(1)), ("entity", Value::int(2)), ("speechMode", Value::int(2))]),
            ]))])),
        ]);
        assert!(speech_ccnc.response(&car_speech, &audio_gen).is_some());
        assert_eq!((speech_ccnc.apps[0], speech_ccnc.speech), (1, 1),
            "active phone speech must not be clobbered by receiver modesChanged");
    }
}

#[cfg(test)]
mod id9_bootstrap_tests {
    use super::*;
    #[test]
    fn initial_receiver_ownership_is_reported_then_claimed_only_if_allowed() {
        for constraint in [100,1000] {
            let info=Value::dict(vec![("modes",Value::dict(vec![("resources",Value::array(vec![Value::dict(vec![
                ("resourceID",Value::int(1)),("transferType",Value::int(1)),("takeConstraint",Value::int(constraint)),("borrowConstraint",Value::int(100)),
            ])]))]))]);
            let mut modes=Modes::id9_initial(&info,true,"ID9 test");
            assert!(!modes.screen_owned()); assert!(modes.audio_owned());
            modes.request_ui(); assert_eq!(modes.screen_owned(),constraint==100);
        }
    }
}

#[cfg(test)]
mod speech_resource_tests {
    use super::*;
    fn take(borrow:i64)->Value { Value::dict(vec![("resources",Value::array(vec![Value::dict(vec![
        ("resourceID",Value::int(2)),("transferType",Value::int(1)),("transferPriority",Value::int(500)),
        ("takeConstraint",Value::int(1000)),("borrowConstraint",Value::int(borrow)),
    ])]))]) }
    #[test] fn temporary_speech_borrows_and_returns_without_taking_permanent_audio() {
        let mut m=Modes::box_initial();
        let before=m.snapshot();
        let (proposal,lease)=m.speech_begin(false).unwrap();
        assert_eq!(m.snapshot(),before,"proposal cannot open gate before ACK");
        assert!(m.commit_aux(&proposal)); assert!(lease.valid(&m)); assert!(m.audio_owned());
        assert_eq!(m.resources[1].permanent,2); assert_eq!(m.speech,1); assert_eq!(m.apps[0],1);
        let end=m.speech_end(&lease).unwrap(); assert!(m.commit_aux(&end));
        assert!(!m.audio_owned()); assert_eq!(m.resources[1].permanent,2); assert_eq!(m.speech,-1);
        assert!(!lease.valid(&m)); assert!(m.speech_end(&lease).is_none());
    }
    #[test] fn normal_reply_respects_user_and_never_borrow_constraints() {
        for (constraint,user,allowed) in [(100,false,true),(500,false,false),(500,true,true),(1000,true,false)] {
            let mut m=Modes::initial(); assert!(m.change(&take(constraint)));
            assert_eq!(m.speech_begin(user).is_some(),allowed);
        }
    }
    #[test] fn receiver_take_invalidates_inflight_and_active_speech_without_restoring_old_owner() {
        let mut m=Modes::box_initial(); let (proposal,_)=m.speech_begin(false).unwrap();
        assert!(m.change(&take(100))); assert!(!m.commit_aux(&proposal));
        let (proposal,lease)=m.speech_begin(false).unwrap(); assert!(m.commit_aux(&proposal));
        assert!(m.change(&take(100))); assert!(!lease.valid(&m));
        let end=m.speech_end(&lease).expect("receiver audio take must still allow ending our own Speaking app");
        assert!(m.commit_aux(&end));assert_eq!(m.apps[0],0);assert_eq!(m.speech,-1);
        assert!(!m.audio_owned());
        let(next,_)=m.speech_begin(false).expect("next reply must use current receiver constraints");assert!(m.commit_aux(&next));
    }
    fn receiver_speech(mode: i64) -> Value {
        Value::dict(vec![("appStates", Value::array(vec![Value::dict(vec![
            ("appStateID", Value::int(1)), ("speechMode", Value::int(mode)),
        ])]))])
    }

    #[test]
    fn speech_placeholder_and_peer_idle_preserve_pending_and_active_recognition() {
        let mut m = Modes::box_initial();
        let (start, lease) = m.recognition_begin().unwrap();
        let epoch = m.audio_epoch;
        for mode in [0, -1] { assert!(m.change(&receiver_speech(mode))); }
        assert_eq!(epoch, m.audio_epoch);
        assert!(m.speech_write_current(&start));
        assert!(m.commit_aux(&start));
        for mode in [0, -1] { assert!(m.change(&receiver_speech(mode))); }
        assert!(lease.valid(&m));
        assert!(m.change(&receiver_speech(1)));
        assert!(!lease.valid(&m));
        let release = m.speech_end(&lease).unwrap();
        assert!(m.change(&receiver_speech(2)));
        assert!(!m.speech_write_current(&release));
        assert!(m.commit_aux(&release));
        assert_eq!((m.apps[0], m.speech), (2, 2));
        assert!(!m.audio_owned());
        assert!(m.change(&receiver_speech(-1)));
        assert!(m.recognition_begin().is_some());
    }

    #[test]
    fn speech_return_cannot_release_a_new_call_after_receiver_retake() {
        let mut m = Modes::box_initial();
        let (start, old) = m.speech_begin(true).unwrap();
        assert!(m.commit_aux(&start));
        assert!(!m.call_can_use_main_audio());
        let delayed = m.speech_end(&old).unwrap();
        assert!(m.change(&take(ANYTIME)));
        let clear = m.speech_end(&old).unwrap();
        assert!(m.commit_aux(&clear));
        let (call, current) = m.call_audio_begin().unwrap();
        assert!(m.commit_call_audio(&call));
        assert!(!m.commit_aux(&delayed));
        assert!(m.speech_end(&old).is_none());
        assert!(current.valid(&m));
    }

    #[test]
    fn receiver_phone_cycle_revokes_speech_without_losing_its_cleanup() {
        let mut m = Modes::box_initial();
        let (start, old) = m.recognition_begin().unwrap();
        assert!(m.commit_aux(&start));
        m.set_phone_entity(2);
        assert!(!old.valid(&m));
        m.set_phone_entity(0);
        assert!(!old.valid(&m));
        let cleanup = m.speech_end(&old).unwrap();
        assert!(m.commit_aux(&cleanup));
        assert!(!m.audio_owned());
        assert!(m.recognition_begin().is_some());
        assert!(Modes::initial().call_can_use_main_audio());
    }

    #[test]
    fn rapid_wake_adopts_only_the_outstanding_speech_borrow() {
        let mut m = Modes::box_initial();
        let (start, old) = m.recognition_begin().unwrap();
        assert!(m.commit_aux(&start));
        let delayed = m.speech_end(&old).unwrap();
        assert!(m.change(&receiver_speech(1)));
        assert!(m.change(&receiver_speech(-1)));
        let (again, current) = m.speech_begin(true).unwrap();
        assert!(m.commit_aux(&again));
        assert!(!m.commit_aux(&delayed));
        assert!(m.speech_end(&old).is_none());
        assert!(current.valid(&m));
        let end = m.speech_end(&current).unwrap();
        assert!(m.commit_aux(&end));
        assert!(!m.audio_owned());
        assert_eq!(m.resources[1].current, 2);
        assert!(m.resources[1].borrows.is_empty());
    }

    #[test]
    fn speech_cannot_take_a_call_borrow_or_commit_across_incoming_call() {
        let mut m = Modes::box_initial();
        let (pending, _) = m.recognition_begin().unwrap();
        let (call, lease) = m.call_audio_begin().unwrap();
        assert!(m.commit_call_audio(&call));
        assert!(m.speech_begin(true).is_none());
        assert!(!m.speech_write_current(&pending));
        assert!(!m.commit_aux(&pending));
        assert!(lease.valid(&m));
    }

    #[test]
    fn failed_mode_transaction_identifies_reason_without_applying_earlier_rows() {
        let mut m = Modes::initial();
        let before = m.resources.clone();
        let request = Value::dict(vec![("resources", Value::array(vec![
            take(ANYTIME).get("resources").unwrap().as_array().unwrap()[0].clone(),
            Value::dict(vec![("resourceID", Value::int(2)), ("transferType", Value::int(99))]),
        ]))]);
        assert_eq!(m.checked_change(&request, std::time::Instant::now()), Err("transfer-type"));
        assert_eq!(m.resources, before);
        assert_eq!(m.checked_change(&receiver_speech(9), std::time::Instant::now()), Err("speech-mode"));
    }

    #[test] fn receiver_speech_update_prevents_old_end_from_clearing_its_app() {
        let mut m=Modes::box_initial();let(proposal,lease)=m.speech_begin(false).unwrap();assert!(m.commit_aux(&proposal));
        assert!(m.change(&Value::dict(vec![("appStates",Value::array(vec![Value::dict(vec![
            ("appStateID",Value::int(1)),("speechMode",Value::int(2)),
        ])]))])));
        assert!(!lease.valid(&m));
        let release = m.speech_end(&lease).unwrap();
        assert!(m.commit_aux(&release));
        assert!(!m.audio_owned());
        assert!(m.speech_end(&lease).is_none());
        assert_eq!((m.apps[0], m.speech), (2, 2));
    }
    #[test] fn navigation_changes_only_its_app_state_and_does_not_invalidate_speech() {
        let mut m=Modes::initial(); let (speech,lease)=m.speech_begin(false).unwrap(); assert!(m.commit_aux(&speech));
        let resource=m.resources.clone(); let (nav,nav_lease)=m.navigation_begin().unwrap(); assert!(m.commit_aux(&nav));
        assert_eq!(m.resources,resource); assert!(lease.valid(&m)); assert!(nav_lease.valid(&m)); assert_eq!(m.apps[2],1);
        let end=m.navigation_end(&nav_lease).unwrap(); assert!(m.commit_aux(&end));
        assert_eq!(m.resources,resource); assert!(lease.valid(&m)); assert_eq!(m.apps[2],0);
        let end=m.speech_end(&lease).unwrap(); assert!(m.commit_aux(&end)); assert!(m.audio_owned());
    }
    #[test] fn acknowledged_aux_transition_merges_over_unrelated_screen_change() {
        for speech in [false,true] {
            let mut m=Modes::box_initial();
            let proposal=if speech {m.speech_begin(false).unwrap().0}else{m.navigation_begin().unwrap().0};
            assert!(m.change(&Value::dict(vec![("resources",Value::array(vec![Value::dict(vec![
                ("resourceID",Value::int(1)),("transferType",Value::int(1)),("transferPriority",Value::int(500)),
                ("takeConstraint",Value::int(1000)),("borrowConstraint",Value::int(1000)),
            ])]))])));
            let screen=m.resources[0].clone();
            assert!(m.commit_aux(&proposal),"ACK must not orphan an accepted app because only screen changed");
            assert_eq!(m.resources[0],screen);
            assert_eq!(m.apps[if speech{0}else{2}],1);
        }
    }
}
