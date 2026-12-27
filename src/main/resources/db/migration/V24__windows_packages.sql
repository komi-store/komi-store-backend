-- Windows apps that ship as a ZIP or MSIX instead of an .exe/.msi.
--
-- windows_package is set only when has_installers_windows is false:
--   {"kind": "app", "tag": "v1.2", "publishedAt": "2026-12-01T..."}
-- kind is "app" (a window app) or "cli" (a command-line tool). TEXT holding
-- JSON, like platform_releases (V22). It is a separate column because shipped
-- clients read has_installers_windows as "can install" and cannot save ZIPs.
ALTER TABLE repos ADD COLUMN IF NOT EXISTS windows_package TEXT;

-- One row per release file, checked once: GitHub gives a replaced file a new
-- asset id. The fetcher inserts rows without a verdict; WindowsPackageWorker
-- opens those files and fills it in (app / cli / none).
CREATE TABLE IF NOT EXISTS windows_package_checks (
    asset_id   BIGINT PRIMARY KEY,
    name       TEXT NOT NULL,
    url        TEXT NOT NULL,
    size       BIGINT NOT NULL,
    verdict    TEXT,
    attempts   INTEGER NOT NULL DEFAULT 0,
    checked_at TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS idx_windows_package_checks_queue
    ON windows_package_checks (asset_id) WHERE verdict IS NULL;
