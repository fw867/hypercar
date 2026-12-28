//! Nice adjustment and diagnostics for the dedicated Android audio pump and AAC worker.

#[cfg(any(target_os = "android", test))]
const TARGET: i32 = -16;

#[cfg(any(target_os = "android", test))]
fn request_audio_policy(nice: Option<i32>) -> bool {
    nice.is_some_and(|n| n >= TARGET)
}

#[cfg(target_os = "android")]
pub(crate) fn current_nice() -> Option<i32> {
    // Android/Linux PRIO_PROCESS with who=0 means the calling thread only.
    unsafe {
        // -1 is also a valid nice value. Only errno can distinguish an error.
        let errno = libc::__errno();
        let saved = *errno;
        *errno = 0;
        let nice = libc::getpriority(libc::PRIO_PROCESS, 0);
        let value = (nice != -1 || *errno == 0).then_some(nice);
        *errno = saved;
        value
    }
}

#[cfg(not(target_os = "android"))]
pub(crate) fn current_nice() -> Option<i32> { None }

#[cfg(target_os = "android")]
pub(crate) fn prioritize(role: &str) {
    // Android can also assign an audio scheduling group. A nice value alone
    // doesn't request that policy. Do this once on the dedicated thread only.
    let initial = current_nice();
    // Attach before naming even when a more favorable nice needs no change.
    let policy = crate::with_env(|env| {
        if !request_audio_policy(initial) { return Ok(false); }
        env.call_static_method("android/os/Process", "setThreadPriority", "(I)V",
            &[jni::objects::JValue::Int(TARGET)])?.v()?;
        Ok(true)
    }).unwrap_or(false);
    // Attaching to ART can rename native threads. Keep /proc identity checks
    // strict so the IO sampler never attributes a recycled TID to this stream.
    let name = if role == "pump" { c"hypercar-audio" } else { c"hypercar-aac" };
    unsafe { libc::pthread_setname_np(libc::pthread_self(), name.as_ptr()); }
    let set = |nice| {
        if unsafe { libc::setpriority(libc::PRIO_PROCESS, 0, nice) } == 0 {
            Ok(())
        } else {
            Err(std::io::Error::last_os_error())
        }
    };
    let report = priority_report(role, crate::audio_pacing::thread_id(), initial, current_nice, set);
    crate::media_log::offer(format!("{report} androidPriorityAccepted={policy}"));
}

#[cfg(not(target_os = "android"))]
pub(crate) fn prioritize(_role: &str) {}

#[cfg(any(target_os = "android", test))]
fn priority_report(
    role: &str,
    tid: i32,
    initial: Option<i32>,
    mut read: impl FnMut() -> Option<i32>,
    mut set: impl FnMut(i32) -> std::io::Result<()>,
) -> String {
    // Android THREAD_PRIORITY_AUDIO, VIDEO and FOREGROUND. A lower nice is more favorable.
    let mut actual = read();
    let mut requested = None;
    let mut last_failure = None;
    for nice in [TARGET, -10, -2] {
        if actual.is_none_or(|current| current <= nice) { break; }
        requested = Some(nice);
        let result = set(nice);
        actual = read();
        let Err(error) = result else { break; };
        last_failure = error.raw_os_error();
        if error.kind() != std::io::ErrorKind::PermissionDenied { break; }
    }
    let granted = actual.is_some_and(|nice| nice <= TARGET);
    let value = |n: Option<i32>| n.map_or_else(|| "NA".into(), |n| n.to_string());
    format!("AUDIO-THREAD: dedicated {role} tid={tid} priorityGranted={granted} targetNice={TARGET} \
        initialNice={} requestedNice={} actualNice={} lastFailureErrno={}",
        value(initial), value(requested), value(actual), value(last_failure))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Error, ErrorKind};

    #[test]
    fn framework_scheduling_preserves_more_favorable_and_unknown_priorities() {
        assert!(request_audio_policy(Some(0)));
        assert!(request_audio_policy(Some(-16)));
        assert!(!request_audio_policy(Some(-19)));
        assert!(!request_audio_policy(None));
    }

    #[test]
    fn preserves_higher_equal_or_unknown_priority() {
        for initial in [Some(-19), Some(-16), None] {
            let line = priority_report("pump", 42, initial, || initial, |_| panic!("unexpected write"));
            assert!(line.starts_with(&format!("AUDIO-THREAD: dedicated pump tid=42 priorityGranted={}", initial.is_some())));
            assert!(line.contains("requestedNice=NA"));
        }
    }

    #[test]
    fn framework_grant_keeps_the_original_nice_and_skips_native_write() {
        let line = priority_report("pump", 42, Some(0), || Some(-16), |_| panic!("duplicate write"));
        assert!(line.contains("initialNice=0 requestedNice=NA actualNice=-16"));
    }

    #[test]
    fn verifies_target_instead_of_trusting_setpriority() {
        for actual in [Some(-16), Some(-1), None] {
            let mut reads = [Some(-1), actual].into_iter();
            let line = priority_report("aac", 43, Some(-1), || reads.next().unwrap(), |nice| {
                assert_eq!(nice, -16);
                Ok(())
            });
            assert!(line.contains(&format!("priorityGranted={}", actual == Some(-16))));
            assert!(line.contains("initialNice=-1 requestedNice=-16"));
        }
    }

    #[test]
    fn retries_only_on_permission_denied_and_stops_before_demotion() {
        for (initial, expected) in [(0, vec![-16, -10, -2]), (-9, vec![-16, -10]), (-14, vec![-16])] {
            let mut attempts = Vec::new();
            let line = priority_report("aac", 43, Some(initial), || Some(initial), |nice| {
                attempts.push(nice);
                Err(ErrorKind::PermissionDenied.into())
            });
            assert_eq!(attempts, expected);
            assert!(line.contains(&format!("actualNice={initial}")));
        }
        let mut attempts = Vec::new();
        priority_report("pump", 42, Some(0), || Some(0), |nice| {
            attempts.push(nice);
            Err(Error::from(ErrorKind::InvalidInput))
        });
        assert_eq!(attempts, [-16]);
    }

    #[test]
    fn rechecks_current_priority_before_fallback() {
        for actual in [Some(-12), None] {
            let mut reads = [Some(0), actual].into_iter();
            priority_report("aac", 43, Some(0), || reads.next().unwrap(), |nice| {
                assert_eq!(nice, -16);
                Err(ErrorKind::PermissionDenied.into())
            });
            assert_eq!(reads.len(), 0);
        }
    }

    #[test]
    fn reports_fallback_without_claiming_audio_priority() {
        let mut reads = [Some(0), Some(0), Some(-10)].into_iter();
        let line = priority_report("pump", 42, Some(0), || reads.next().unwrap(), |nice| {
            if nice == -16 { Err(ErrorKind::PermissionDenied.into()) } else { Ok(()) }
        });
        assert!(line.contains("priorityGranted=false targetNice=-16 initialNice=0 requestedNice=-10 actualNice=-10"));
    }
}
