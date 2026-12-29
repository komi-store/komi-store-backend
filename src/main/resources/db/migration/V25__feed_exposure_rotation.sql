-- What the feed needs to rank a repo the same way all day, and to forget old
-- showings. Both columns describe the state BEFORE the last showing, so a
-- rebuild later the same day still sees what the first build saw.
-- shown_count stays the lifetime total, for /internal/metrics only.
--
-- shown_before: how often the repo was shown before last_shown_epochday, with
-- old showings fading out (CooldownFactor.faded).
ALTER TABLE feed_exposure ADD COLUMN IF NOT EXISTS previous_shown_epochday INTEGER;
ALTER TABLE feed_exposure ADD COLUMN IF NOT EXISTS shown_before REAL NOT NULL DEFAULT 0;
