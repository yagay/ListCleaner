# Manager-independent runtime (test)

- Normal list filtering, ranking, text-selection, and other Hook rules remain in their owning system/app processes. No ContentProvider acquisition is performed by capture writers.
- Process-local observations are bounded and pulled via dynamically registered receivers plus UID-authenticated Binder. Manager registers while visible; explicit previews receive a bounded two-minute lease. Broadcasts are registered-only and never target manifest components. Launcher inventory scans now run on authenticated manager requests; callbacks only mark the inventory dirty. Old captures may be unavailable after the owning process restarts; existing persisted manager observations are retained.
- Notification shade filtering remains presentation-only; SystemUI accumulates bounded package/channel/category metadata. The existing user-authorized notification listener is connected only for foreground inventory and explicit dismissal; protected notifications are never cancelled. OEMs may briefly rebind an approved service after boot; it immediately requests unbind outside a foreground session.
- Root component guard also schedules system_server repair for boot, unlock and package add/replace. The existing one-shot root job stays as a recovery fallback; it no longer initializes manager catalogs/LSPosed UI synchronization on cold start. No polling foreground service or app keep-alive is introduced.
- Bump Hook compatibility generation; reload injected processes after installation. Older hooks cannot deliver through the removed capture provider.

## Device acceptance (not CI)

1. Open manager, synchronize rules, exit via Home and remove it from Recents. Wait for preview lease expiry if a native preview was used. Kill the cached manager process with `adb shell am kill com.yagay.ListCleaner` (not force-stop). Check PID and ActivityTaskManager START logs.
2. Exercise single/multi-share, Open With, Direct Share, text selection, launcher shortcut, tiles/widget surfaces, settings, notifications. Rules must still apply and must not start the manager Activity or process via capture.
3. Reopen manager. Confirm fresh eligible runtime observations, shortcut inventory, category/channel history, per-user separation and real system preview. No notification text is collected.
4. Confirm foreground notification scan/dismiss, protected rows, and post-background listener unbind. Test on AOSP and OxygenOS; verify vendor-specific missing Hook paths fail open.
5. Reboot, unlock, update/reinstall an app with an explicitly disabled component, and confirm repair in system_server or one-shot fallback. Confirm removing a desired rule prevents repair. 
6. Confirm manager-triggered rule update/ACK and no new system_server or SystemUI exceptions.

No runtime verification is implied by source changes. OEM framework registration and notification listener lifecycle require actual device tests.
