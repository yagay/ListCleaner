package com.yagay.ListCleaner.domain

/**
 * Only authenticated framework/Resolver captures cross the pull-only IPC boundary. It never transports rule changes.
 * The manager owns the private storage; hook processes must not edit RemotePreferences.
 */
object RuntimeCaptureContract {
    const val AUTHORITY = "com.yagay.ListCleaner.runtime-capture"
    const val METHOD_PUBLISH = "publish_capture_v1"
    const val METHOD_PUBLISH_OBSERVED = "publish_observed_v1"
    const val KEY_OBSERVED_OP = "observed_op"
    const val KEY_OBSERVED_KIND = "observed_kind"
    const val KEY_OBSERVED_USER = "observed_user"
    const val KEY_OBSERVED_ENTRIES = "observed_entries"
    const val KEY_OBSERVED_AT = "observed_at"
    const val MAX_OBSERVED_IPC_CHARS = 350_000
    const val METHOD_PUBLISH_PICKER = "publish_picker_v1"
    const val KEY_PICKER = "picker_snapshot"
    const val PICKER_PREFS = "picker_runtime_local_v1"
    const val KEY_SHORTCUT_CAPTURED_AT = "shortcut_captured_at"
    const val OP_REPLACE_KIND = "replace_kind"
    const val OP_MERGE = "merge"
    /** Dedicated write-only Launcher snapshot; no remote rule/config edits. */
    const val METHOD_PUBLISH_SHORTCUTS = "publish_shortcuts_v1"
    const val KEY_SHORTCUTS = "shortcuts_snapshot"
    const val KEY_SHORTCUT_USER = "shortcut_user"
    const val KEY_LAUNCHER_PACKAGE = "launcher_package"
    const val MAX_SHORTCUT_IPC_CHARS = 350_000
    const val METHOD_PUBLISH_NOTIFICATION_HISTORY = "publish_notification_history_v2"
    const val KEY_NOTIFICATION_HISTORY = "notification_history"
    const val PREFS = "runtime_interface_captures_v1"
    const val KEY_SNAPSHOT = "snapshot"
    const val KEY_ORDERED = "ordered"
    const val MAX_IPC_CHARS = RuntimeInterfaceSnapshotCodec.MAX_CHARS
}
