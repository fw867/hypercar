//! One vehicle appearance per AirPlay attachment, replayed to each new CMD connection.
use std::sync::Arc;
use tokio::sync::watch;

pub(super) const HU_THEME_CHANGE: u32 = 0x18078;

#[derive(Clone, Copy, Debug, Default)]
pub(super) struct Mode {
    pub(super) epoch: u64,
    explicit_ui: bool,
    pub(super) night: Option<bool>,
}

#[derive(Clone, Debug)]
pub(crate) struct ThemeSource(watch::Sender<Mode>);

impl Default for ThemeSource {
    fn default() -> Self {
        Self(watch::Sender::new(Mode::default()))
    }
}

impl ThemeSource {
    #[cfg(test)]
    pub(crate) fn night(&self) -> Option<bool> { self.0.borrow().night }

    pub(crate) fn attach(&self) -> Arc<ThemeLink> {
        let mut epoch = 0;
        self.0.send_modify(|mode| {
            epoch = mode.epoch.wrapping_add(1);
            *mode = Mode { epoch, ..Mode::default() };
        });
        Arc::new(ThemeLink { source: self.clone(), epoch })
    }

    pub(super) fn subscribe(&self) -> watch::Receiver<Mode> {
        let mut rx = self.0.subscribe();
        rx.mark_changed();
        rx
    }
}

#[derive(Debug)]
pub(crate) struct ThemeLink {
    source: ThemeSource,
    epoch: u64,
}

impl ThemeLink {
    pub(crate) fn ui(&self, night: bool) { self.update(night, true); }
    pub(crate) fn legacy(&self, night: bool) { self.update(night, false); }

    fn update(&self, night: bool, explicit_ui: bool) {
        self.source.0.send_if_modified(|mode| {
            if mode.epoch != self.epoch || mode.explicit_ui && !explicit_ui { return false; }
            mode.explicit_ui = explicit_ui;
            mode.night.replace(night) != Some(night)
        });
    }
}

impl Drop for ThemeLink {
    fn drop(&mut self) {
        self.source.0.send_if_modified(|mode| mode.epoch == self.epoch && mode.night.take().is_some());
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn receiver_theme_retires_old_signals_and_only_replays_known_values() {
        let source = ThemeSource::default();
        let old = source.attach();
        let mut rx = source.subscribe();
        assert_eq!(rx.borrow_and_update().night, None);
        old.legacy(true);
        assert_eq!(rx.borrow_and_update().night, Some(true));
        old.ui(true);
        old.legacy(false);
        assert!(!rx.has_changed().unwrap());
        let current = source.attach();
        assert_eq!(rx.borrow_and_update().night, None);
        current.legacy(false);
        old.ui(true);
        drop(old);
        assert_eq!(rx.borrow_and_update().night, Some(false));
        drop(current);
        assert_eq!(source.subscribe().borrow().night, None);
    }
}
