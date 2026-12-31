# Optional launcher entry
Settings > Appearance > App entry > Hide launcher icon changes only the LauncherEntry activity alias. MainActivity retains a separate MAIN/MODULE_SETTINGS entry for LSPosed. Default: visible. Reset UI settings restores the alias. Component state persists independently per Android user; no additional service, root command or Hook is required.
On Android 10+ some launchers may synthesize an app-details entry for apps without a visible launcher activity. This setting does not hide the installed package or change system visibility policies.
Recovery if LSPosed is unavailable: adb shell pm enable --user 0 com.yagay.ListCleaner/.LauncherEntry (replace 0 with the relevant user).
Device checks: open via LSPosed before hiding; enable/disable the alias while the manager remains open; exit and reopen from LSPosed; restore the alias; verify after reboot and update. Existing home-screen shortcuts may need re-adding because the launcher component changed.
