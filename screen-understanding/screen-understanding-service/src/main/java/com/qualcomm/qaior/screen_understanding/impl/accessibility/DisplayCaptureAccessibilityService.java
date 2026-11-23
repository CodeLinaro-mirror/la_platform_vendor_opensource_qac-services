/*
 * Copyright (c) Qualcomm Technologies, Inc. and/or its subsidiaries.
 * SPDX-License-Identifier: BSD-3-Clause-Clear
 */

package com.qualcomm.qaior.screen_understanding.impl.accessibility;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.util.Log;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import com.qualcomm.qaior.screen_understanding.R;
import com.qualcomm.qaior.screen_understanding.impl.bridge.NativeBridge;
import com.qualcomm.qaior.screen_understanding.impl.utils.Commands;
import com.qualcomm.qaior.screen_understanding.impl.utils.SharedObjects;
import com.qualcomm.qaior.screen_understanding.impl.accessibility.dispatch.CaptureCallback;
import com.qualcomm.qaior.screen_understanding.impl.accessibility.dispatch.EventDispatcher;
import com.qualcomm.qaior.screen_understanding.impl.accessibility.dispatch.RootNodeProvider;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import androidx.core.app.NotificationCompat;

public class DisplayCaptureAccessibilityService extends AccessibilityService 
    implements CaptureCallback, RootNodeProvider {
    private String logTag = "ScreenUnderstanding.AccessibilityService";

    private boolean ongoingSession = false;
    private long sessionId = -1;
    private boolean isReceiverRegistered = false;

    private EventDispatcher eventDispatcher;

    /**
     * Mirror of AccessibilityServiceInfo.packageNames for the active session.
     * Written on the main thread (startSession/updateConfig/stopSession).
     * Read from any thread in onCapture — volatile ensures visibility.
     */
    private volatile Set<String> allowedPackages = Collections.emptySet();

    private static final String NOTIFICATION_CHANNEL_ID = "accessibility_screen_capture";
    private static final int NOTIFICATION_ID = 2001;
    private static final String UNKNOWN_PACKAGE = "Unknown";
    private NotificationManager notificationManager;

    /** WhatsApp-specific capture filters. */
    private static final String WHATSAPP_PACKAGE = "com.whatsapp";
    private static final String WHATSAPP_ACTION_MODE_BAR_ID = "com.whatsapp:id/action_mode_bar";
    private static final int ACCESSIBILITY_TREE_MAX_DEPTH = 40;

    // BroadcastReceiver for commands
    private final BroadcastReceiver commandReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null)
                return;

            int command = intent.getIntExtra(Commands.COMMAND, -1);
            String config = intent.getStringExtra(Commands.CONFIG);
            sessionId = intent.getLongExtra("sessionId", -1L);
            Log.i(logTag, "command received " + command);

            switch (command) {
                case Commands.CMD_START_SESSION:
                    startSession(config);
                    break;
                case Commands.CMD_UPDATE_SESSION:
                    updateConfig(config);
                    break;
                case Commands.CMD_STOP_SESSION:
                    stopSession(config);
                    break;
                case Commands.CMD_SET_CAPTURE_POLICY:
                    setCapturePolicy(intent);
                    break;
                default:
                    Log.w(logTag, "unknown command " + command);
            }
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        Log.i(logTag, "Service connected");

        // Initialise EventDispatcher (owns its own HandlerThread).
        eventDispatcher = new EventDispatcher(this, this);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        eventDispatcher.setScreenSize(dm.widthPixels, dm.heightPixels);

        notificationManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        createNotificationChannel();

        // Register BroadcastReceiver (RECEIVER_EXPORTED requires API 33+)
        IntentFilter filter = new IntentFilter(Commands.ACTION_FORWARD_TO_ACCESSIBILITY);
        registerReceiver(commandReceiver, filter, "com.qualcomm.qaior.permission.SCREEN_CAPTURE",
            null, RECEIVER_EXPORTED);
        isReceiverRegistered = true;

        Log.i(logTag, "checking pending commands");
        getPendingCommands();
    }

    @Override
    public void onInterrupt() {
        Log.w(logTag, "Service interrupted");
    }

    @Override
    public void onDestroy() {
        long activeSessionId = sessionId;
        ongoingSession = false;
        sessionId = -1;
        allowedPackages = Collections.emptySet();

        if (activeSessionId >= 0) {
            NativeBridge bridge = SharedObjects.getNativeBridge();
            if (bridge != null && bridge.isConnected()) {
                bridge.destroySession(activeSessionId);
            }
        }

        if (isReceiverRegistered) {
            try {
                unregisterReceiver(commandReceiver);
            } catch (IllegalArgumentException e) {
                Log.w(logTag, "Receiver was not registered", e);
            }
        }
        if (eventDispatcher != null) {
            eventDispatcher.shutdown();
        }
        super.onDestroy();
    }

    /**
     * Creates notification channel for screen capture indicator.
     */
    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Screen Capture Indicator",
            NotificationManager.IMPORTANCE_LOW
        );
        channel.setDescription("Shows when accessibility service is capturing screen");
        channel.setShowBadge(false);

        if (notificationManager != null) {
            notificationManager.createNotificationChannel(channel);
        }
    }

    /**
     * Builds notification for recording.
     */
    private Notification buildRecordingNotification() {
        return new NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_recording_dot)
            .setContentTitle("Recording Screen")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setShowWhen(false)
            .build();
    }

    /**
     * Shows recording notification when a session is active.
     */
    private void showRecordingNotification() {
        if (!ongoingSession) {
            hideRecordingNotification();
            return;
        }

        if (notificationManager != null) {
            notificationManager.notify(NOTIFICATION_ID, buildRecordingNotification());
            Log.i(logTag, "Recording notification shown");
        }
    }

    /**
     * Hides the recording notification.
     */
    private void hideRecordingNotification() {
        if (notificationManager != null) {
            notificationManager.cancel(NOTIFICATION_ID);
            Log.i(logTag, "Recording notification hidden");
        }
    }

    private void startSession(String config) {
        Log.i(logTag, "new session starts here");
        ongoingSession = true;

        try {
            JSONObject configJson = new JSONObject(config);
            Log.i(logTag, "start config" + config);

            JSONArray appListJsonArray = configJson.optJSONArray("appList");
            if (appListJsonArray != null) {
                // get packageNames
                String[] packageNames = new String[appListJsonArray.length()];
                for (int i = 0; i < appListJsonArray.length(); i++) {
                    packageNames[i] = appListJsonArray.getJSONObject(i).getString("packageName");
                    // TODO: add a global map structure to save package names and isSensitive to
                    // enable saving only non-sensitive data
                }

                // modify accessibility service here
                AccessibilityServiceInfo info = getServiceInfo();
                if (info != null) {
                    Log.i(logTag, "starting new session for :" + Arrays.toString(packageNames));
                    info.packageNames = packageNames;
                    // Apply the updated config
                    setServiceInfo(info);
                }

                allowedPackages = new HashSet<>(Arrays.asList(packageNames));

                showRecordingNotification();
            }
        } catch (JSONException e) {
            Log.e(logTag, "Failed to create JSON for start session.", e);
        }

        if (eventDispatcher != null) {
            eventDispatcher.reset();
        }
    }

    private void stopSession(String config) {
        Log.i(logTag, "session ends here");
        ongoingSession = false;
        sessionId = -1;
        allowedPackages = Collections.emptySet();

        Log.i(logTag, "stop config" + config);

        // modify accessibility service here
        // set package names to empty array
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.packageNames = new String[] {}; // Empty array means listen to no packages
            setServiceInfo(info); // Apply the updated config
        }

        if (eventDispatcher != null) {
            eventDispatcher.reset();
        }

        // Hide notification
        hideRecordingNotification();
    }

    private void updateConfig(String config) {
        if (!ongoingSession) {
            return;
        }

        Log.i(logTag, "config modified here");
        try {
            JSONObject configJson = new JSONObject(config);
            Log.i(logTag, "update config" + config);

            JSONArray appListJsonArray = configJson.optJSONArray("appList");
            if (appListJsonArray != null) {
                // get packageNames
                String[] packageNames = new String[appListJsonArray.length()];
                for (int i = 0; i < appListJsonArray.length(); i++) {
                    packageNames[i] = appListJsonArray.getJSONObject(i).getString("packageName");
                    // TODO: add a global map structure to save package names and isSensitive to
                    // enable saving only non-sensitive data
                }

                // modify accessibility service here
                AccessibilityServiceInfo info = getServiceInfo();
                if (info != null) {
                    Log.i(logTag, "updating session for :" + Arrays.toString(packageNames));
                    info.packageNames = packageNames;
                    // Apply the updated config
                    setServiceInfo(info);
                }

                allowedPackages = new HashSet<>(Arrays.asList(packageNames));
            }

            // Update notification visibility
            if (!ongoingSession) {
                hideRecordingNotification();
            }

        } catch (JSONException e) {
            Log.e(logTag, "Failed to create JSON for update config.", e);
        }
    }

    /**
     * Updates the capture policy at runtime. Only allowed when no session is running.
     *
     * Usage:
     *   adb shell am broadcast \
     *     -a com.qualcomm.qaior.screen_understanding.impl.FORWARD_TO_ACCESSIBILITY \
     *     --ei command 4 --ez on_window_transition true --ei render_settle_max_ms 2000
     */
    private void setCapturePolicy(Intent intent) {
        boolean onWindowTransition = intent.getBooleanExtra("on_window_transition", false);
        int renderSettleMaxMs = intent.getIntExtra("render_settle_max_ms", -1);
        if (ongoingSession) {
            Log.w(logTag, "Cannot change capture policy while session is in progress");
            return;
        }
        if (eventDispatcher == null) {
            Log.w(logTag, "Cannot change capture policy: eventDispatcher not initialized");
            return;
        }
        eventDispatcher.setOnWindowTransition(onWindowTransition);
        if (renderSettleMaxMs > 0) {
            eventDispatcher.setRenderSettleMaxMs(renderSettleMaxMs);
        }
        Log.i(logTag, "Capture policy updated: on_window_transition=" + onWindowTransition
                + " render_settle_max_ms="
                + (renderSettleMaxMs > 0 ? renderSettleMaxMs : "unchanged"));
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || !ongoingSession || eventDispatcher == null) return;

        // Prefer the package currently owning the active
        // window, and fall back to the event package only when the root is unavailable.
        String activeWindowPackage = getActiveWindowPackage();
        String eventPackage = event.getPackageName() != null
                ? event.getPackageName().toString() : null;
        String routedPackage = resolveRoutedPackage(activeWindowPackage, eventPackage);

        String skippedPackage = firstSkippedPackage(activeWindowPackage, eventPackage);
        if (!isUnknownPackage(routedPackage)) {
            eventDispatcher.handlePackageChange(routedPackage);
        }

        // Skips if either the active window package or the event package
        // belongs to launcher/system/disabled app rules.
        if (skippedPackage != null) {
            Log.d(logTag, "Skip capture: eventPackage=" + eventPackage
                    + " activeWindowPackage=" + activeWindowPackage);
            return;
        }

        // Drop events whose package cannot be resolved. Forwarding "Unknown" would
        // pollute package-scoped scroll/click state and downstream capture metadata.
        if (isUnknownPackage(routedPackage)) {
            Log.d(logTag, "PackageName is Unknown, skipping capture");
            return;
        }

        // Preserve the routed package on the copied event so EventDispatcher state
        // uses the same package identity for click, scroll, window, and trailing paths.
        eventDispatcher.handleEvent(AccessibilityEvent.obtain(event), routedPackage);
    }

    /**
     * Reads the pending command queue from SharedPreferences, parses with org.json,
     * and executes each command. The stored format is a JSON array of objects:
     *   [{"command": 1, "config" : ""}, {"command": 2, "config": ""}, ...]
     */
    private void getPendingCommands() {
        SharedPreferences prefs = getSharedPreferences("pending_commands", MODE_PRIVATE);
        sessionId = prefs.getLong("sessionId", -1);
        String json = prefs.getString("command_queue", null);
        if (json == null || json.isEmpty()) {
            Log.i(logTag, "0 commands pending");
            return;
        }

        try {
            JSONArray queue = new JSONArray(json);
            Log.i(logTag, queue.length() + " commands pending");

            for (int i = 0; i < queue.length(); i++) {
                JSONObject item = queue.optJSONObject(i);
                if (item == null) {
                    Log.w(logTag, "Skipping malformed queue item at index " + i);
                    continue;
                }

                int cmd = item.optInt(Commands.COMMAND, -1);
                String config = item.optString(Commands.CONFIG, "No config");
                Log.i(logTag, "executing command " + cmd);

                switch (cmd) {
                    case Commands.CMD_START_SESSION:
                        startSession(config);
                        break;
                    case Commands.CMD_UPDATE_SESSION:
                        updateConfig(config);
                        break;
                    case Commands.CMD_STOP_SESSION:
                        stopSession(config);
                        break;
                    default:
                        Log.w(logTag, "unknown command " + cmd);
                }
            }

            // Optional: clear the queue after executing to avoid re-running on next startup.
            prefs.edit().remove("command_queue").apply();

        } catch (JSONException e) {
            Log.w(logTag, "Failed to parse pending commands JSON, ignoring.", e);
        }
    }

    // -------------------------------------------------------------------------
    // CaptureCallback implementation
    // -------------------------------------------------------------------------

    @Override
    public void onCapture(String appName, int eventType, long timestampMs, String tag) {
        if (!ongoingSession || sessionId < 0) {
            Log.d(logTag, "onCapture: dropping capture because no session is active");
            return;
        }

        Set<String> allowed = allowedPackages;
        String tagReason = getTagReason(tag);

        String activePackage = getActiveWindowPackage();

        if (isUnknownPackage(appName)) {
            Log.d(logTag, "onCapture: dropping unknown package");
            return;
        }
        if (shouldSkipByEitherPackage(appName, activePackage)) {
            Log.d(logTag, "onCapture: dropping skipped package: intended="
                    + appName + " activePackage=" + activePackage);
            return;
        }

        // Primary guard: drop captures for packages not in the session allow-list.
        if (!allowed.isEmpty() && !allowed.contains(appName)) {
            Log.d(logTag, "onCapture: dropping non-session package: " + appName);
            return;
        }

        // Secondary guard for timer-fired captures (window_settled, scroll_final):
        // by the time the debounce/trailing delay expires the user may have navigated
        // to a non-session app (e.g. home screen). Verify the current active window
        // is still an allowed package before forwarding to NativeBridge.
        if (hasTagReason(tag, "window_settled") || hasTagReason(tag, "scroll_final")) {
            if (activePackage != null && !allowed.isEmpty() && !allowed.contains(activePackage)) {
                Log.d(logTag, "onCapture: dropping " + tagReason
                        + " — active window is non-session package: " + activePackage);
                return;
            }
        }

        boolean isWhatsAppCapture = WHATSAPP_PACKAGE.equalsIgnoreCase(nonBlankPackage(appName));

        if (isWhatsAppCapture && shouldSkipWhatsAppCapture(eventType, tag)) {
            return;
        }

        NativeBridge bridge = SharedObjects.getNativeBridge();
        if (bridge != null && bridge.isConnected()) {
            if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
                long captureLatencyMs = System.currentTimeMillis() - timestampMs;
                Log.i(logTag, "[TAP_LATENCY] tap_time_ms=" + timestampMs
                        + " capture_triggered_ms=" + System.currentTimeMillis()
                        + " tap_to_capture_ms=" + captureLatencyMs);
            }
            // Single decoded record of WHAT triggered this capture — one line per capture that
            // actually reaches native, sitting immediately before the NativeBridge log below.
            // Java dispatch passes wall-clock milliseconds. Convert to the
            // native-facing monotonic nanosecond domain used by display frames.
            long timestampNs = wallClockMsToMonotonicNs(timestampMs);
            Log.i(logTag, "[CAPTURE_TRIGGER] event=" + eventTypeName(eventType)
                    + " reason=" + describeReason(eventType, tag)
                    + " app=" + appName
                    + " ts_ms=" + timestampMs
                    + " ts_ns=" + timestampNs
                    + " tag=" + (tag == null || tag.isEmpty() ? "-" : tag));
            bridge.triggerCapture(sessionId, appName, eventType, timestampNs, tag);
        } else {
            Log.e(logTag, "NativeBridge not connected");
        }
    }

    private static long wallClockMsToMonotonicNs(long timestampMs) {
        long nowWallMs = System.currentTimeMillis();
        long nowNs = System.nanoTime();
        long ageMs = nowWallMs - timestampMs;
        return ageMs > 0L ? nowNs - (ageMs * 1_000_000L) : nowNs;
    }

    /** Helper functions for tags */

    /** Human-readable AccessibilityEvent type for capture-trigger logging. */
    private static String eventTypeName(int eventType) {
        switch (eventType) {
            case AccessibilityEvent.TYPE_VIEW_CLICKED:           return "CLICK";
            case AccessibilityEvent.TYPE_VIEW_SCROLLED:          return "SCROLL";
            case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED:   return "STATE_CHANGED";
            case AccessibilityEvent.TYPE_WINDOWS_CHANGED:        return "WINDOWS_CHANGED";
            case AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED: return "CONTENT_CHANGED";
            default:                                             return "TYPE_" + eventType;
        }
    }

    /** Maps (eventType, tag) to the specific capture reason. */
    private static String describeReason(int eventType, String tag) {
        String tagReason = getTagReason(tag);
        if ("window_settled".equals(tagReason))      return "window_settled";
        if ("scroll_final".equals(tagReason))        return "trailing_scroll";
        if ("scroll_highvel_prev".equals(tagReason)) return "highvel_intermediate";
        if ("user_scroll".equals(tagReason))         return "user_scroll";
        if ("content_changed".equals(tagReason))     return "content_changed";
        if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED)           return "user_click";
        if (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED)          return "user_scroll";
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return "content_changed";
        return "other";
    }

    // Structured tags use "reason;key=value"; readable logs and timer guards
    // intentionally depend only on the first token.
    private static String getTagReason(String tag) {
        if (tag == null || tag.isEmpty()) return "";
        int separator = tag.indexOf(';');
        return separator >= 0 ? tag.substring(0, separator) : tag;
    }

    private static boolean hasTagReason(String tag, String reason) {
        return reason.equals(getTagReason(tag));
    }

    // -------------------------------------------------------------------------
    // Package Level checks helper functions
    // -------------------------------------------------------------------------

    private String getActiveWindowPackage() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        try {
            CharSequence pkg = root.getPackageName();
            return pkg != null ? pkg.toString() : null;
        } finally {
            root.recycle();
        }
    }

    private static String packageOnly(String packageName) {
        if (packageName == null) return null;
        int separator = packageName.indexOf('/');
        String value = separator >= 0 ? packageName.substring(0, separator) : packageName;
        return value.trim();
    }

    private static String nonBlankPackage(String packageName) {
        String normalized = packageOnly(packageName);
        return normalized == null || normalized.isEmpty() ? null : normalized;
    }

    private static boolean isUnknownPackage(String packageName) {
        String normalized = nonBlankPackage(packageName);
        return normalized == null || UNKNOWN_PACKAGE.equalsIgnoreCase(normalized);
    }

    /**
    * Resolve the app identity: active window first, event package second, then
    * Unknown. This is used for routing state and capture metadata, not for
    * session authorization.
    */
    private static String resolveRoutedPackage(String activeWindowPackage, String eventPackage) {
        String active = nonBlankPackage(activeWindowPackage);
        if (active != null) return active;

        String event = nonBlankPackage(eventPackage);
        if (event != null) return event;

        return UNKNOWN_PACKAGE;
    }

    /**
    * During app transitions, active-window and event packages can differ, so
    * reject when either package belongs to launcher, system, or disabled app rules.
    */
    private String firstSkippedPackage(String firstPackage, String secondPackage) {
        String first = nonBlankPackage(firstPackage);
        String second = nonBlankPackage(secondPackage);

        if (first != null && shouldSkipPackage(first)) return first;
        if (second != null && !second.equals(first) && shouldSkipPackage(second)) return second;
        return null;
    }

    /**
    * During app transitions, active-window and event packages can differ, so
    * reject when either package belongs to launcher, system, or disabled app rules.
    */
    private boolean shouldSkipByEitherPackage(String firstPackage, String secondPackage) {
        return firstSkippedPackage(firstPackage, secondPackage) != null;
    }

    /**
    * Default launcher, known launcher, system package, and configured disabled
    * exact/prefix rules are excluded from capture.
    */
    private boolean shouldSkipPackage(String packageName) {
        String normalizedPkg = nonBlankPackage(packageName);
        if (normalizedPkg == null) return false;

        String defaultLauncher = getDefaultLauncherPackage();
        if (defaultLauncher != null && normalizedPkg.equalsIgnoreCase(defaultLauncher)) {
            Log.d(logTag, "Skip capture: " + normalizedPkg + " is the default launcher");
            return true;
        }

        if (normalizedPkg.equalsIgnoreCase(getPackageName())) {
            Log.d(logTag, "Skip capture: " + normalizedPkg + " is this service package");
            return true;
        }

        if (resourceArrayContainsPackage(R.array.known_launcher_pkgs, normalizedPkg)) {
            Log.d(logTag, "Skip capture: " + normalizedPkg + " is a known launcher");
            return true;
        }

        if (resourceArrayContainsPackage(R.array.system_pkgs_to_skip, normalizedPkg)) {
            Log.d(logTag, "Skip capture: " + normalizedPkg + " is a system package");
            return true;
        }

        if (matchesDisabledRule(normalizedPkg)) {
            Log.d(logTag, "Skip capture: " + normalizedPkg + " disabled by configured rule");
            return true;
        }

        return false;
    }

    private String getDefaultLauncherPackage() {
        Intent homeIntent = new Intent(Intent.ACTION_MAIN);
        homeIntent.addCategory(Intent.CATEGORY_HOME);

        PackageManager pm = getPackageManager();
        ResolveInfo resolveInfo = pm.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY);
        if (resolveInfo == null || resolveInfo.activityInfo == null) return null;

        String packageName = resolveInfo.activityInfo.packageName;
        if ("android".equals(packageName)) return null;
        return packageName;
    }


    private boolean resourceArrayContainsPackage(int resId, String normalizedPkg) {
        for (String candidate : getResources().getStringArray(resId)) {
            String rule = nonBlankPackage(candidate);
            if (rule != null && normalizedPkg.equalsIgnoreCase(rule)) return true;
        }
        return false;
    }

    private boolean matchesDisabledRule(String normalizedPkg) {
        for (String candidate : getResources().getStringArray(R.array.disabled_apps)) {
            String rule = nonBlankPackage(candidate);
            if (rule == null) continue;
            if (normalizedPkg.equalsIgnoreCase(rule)) return true;
            if (normalizedPkg.regionMatches(true, 0, rule, 0, rule.length())) return true;
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // WhatsApp-specific helper functions
    // -------------------------------------------------------------------------

    private static final class WhatsAppTreeState {
        boolean hasActionBarOverlay;
        boolean hasEditText;
        boolean hasNonEmptyText;
        String selectedTabFromTabBar;
        String firstSelectedText;

        String selectedTab() {
            return selectedTabFromTabBar != null ? selectedTabFromTabBar : firstSelectedText;
        }
    }


    private static boolean isWhatsAppGateCapture(int eventType, String tag) {
        String reason = getTagReason(tag);
        return eventType == AccessibilityEvent.TYPE_VIEW_CLICKED
                || eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
                || eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                || eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                || "window_settled".equals(reason)
                || "content_changed".equals(reason)
                || "scroll_final".equals(reason)
                || "scroll_highvel_prev".equals(reason)
                || "user_scroll".equals(reason);
    }

    private static boolean isWhatsAppNonScrollCapture(int eventType, String tag) {
        String reason = getTagReason(tag);
        return eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED
                && !"scroll_final".equals(reason)
                && !"scroll_highvel_prev".equals(reason)
                && !"user_scroll".equals(reason);
    }

    private boolean shouldSkipWhatsAppCapture(int eventType, String tag) {
        boolean shouldApplyScreenGate = isWhatsAppGateCapture(eventType, tag);
        boolean shouldApplyEmptyTreeCheck = isWhatsAppNonScrollCapture(eventType, tag);
        if (!shouldApplyScreenGate && !shouldApplyEmptyTreeCheck) return false;

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            Log.d(logTag, "WhatsApp capture skipped: active root is null");
            return true;
        }

        try {
            WhatsAppTreeState state = collectWhatsAppTreeState(root);
            if (!state.hasActionBarOverlay) {
                state.hasActionBarOverlay =
                        hasVisibleNodeByViewId(root, WHATSAPP_ACTION_MODE_BAR_ID);
            }

            // Keep WhatsApp captures focused on useful conversation screens before
            // forwarding the request to native capture.
            if (shouldApplyScreenGate
                    && !shouldCaptureWhatsAppScreen(root, state,
                            eventType == AccessibilityEvent.TYPE_VIEW_CLICKED)) {
                Log.d(logTag, "onCapture: dropping WhatsApp capture for non-conversation screen");
                return true;
            }

            // WhatsApp click/window captures should have useful text in the
            // accessibility tree. Scroll captures are exempt because the tree can
            // lag behind fast scrolling.
            if (shouldApplyEmptyTreeCheck && !state.hasNonEmptyText) {
                Log.d(logTag, "onCapture: dropping WhatsApp capture with no text in accessibility tree");
                return true;
            }

            return false;
        } finally {
            root.recycle();
        }
    }

    /**
     * Accept WhatsApp screens that can contain conversation content. Profile,
     * media-viewer, and action-mode overlay states are skipped.
     */
    private boolean shouldCaptureWhatsAppScreen(AccessibilityNodeInfo root,
            WhatsAppTreeState state, boolean isClick) {
        // Selection/action mode shows transient controls such as Reply, Delete,
        // and Forward. Non-click captures should skip this overlay.
        if (!isClick && state.hasActionBarOverlay) {
            Log.d(logTag, "WhatsApp capture skipped: action bar overlay is visible");
            return false;
        }

        String activeScreenClass = safeString(root.getClassName());
        if (isWhatsAppProfileScreen(activeScreenClass)) {
            Log.d(logTag, "WhatsApp capture skipped: profile screen");
            return false;
        }
        if (isWhatsAppMediaViewerScreen(activeScreenClass)) {
            Log.d(logTag, "WhatsApp capture skipped: media viewer screen");
            return false;
        }

        String selectedTab = state.selectedTab();
        if ("Chats".equalsIgnoreCase(selectedTab)) {
            return true;
        }

        return state.hasEditText;
    }

    private static boolean isWhatsAppProfileScreen(String screenClass) {
        return containsIgnoreCase(screenClass, "com.whatsapp.profile.ui");
    }

    private static boolean isWhatsAppMediaViewerScreen(String screenClass) {
        if (screenClass == null || screenClass.isEmpty()) return false;

        if (startsWithIgnoreCase(screenClass, "android.")
                || startsWithIgnoreCase(screenClass, "androidx.")) {
            return false;
        }

        return containsIgnoreCase(screenClass, "media")
                || containsIgnoreCase(screenClass, "gallery")
                || containsIgnoreCase(screenClass, "image")
                || containsIgnoreCase(screenClass, "video")
                || containsIgnoreCase(screenClass, "viewer")
                || containsIgnoreCase(screenClass, "photoviewer")
                || containsIgnoreCase(screenClass, "videoplayer")
                || containsIgnoreCase(screenClass, "mediaview")
                || containsIgnoreCase(screenClass, "catalog")
                || containsIgnoreCase(screenClass, "web_view")
                || containsIgnoreCase(screenClass, "browser");
    }

    private static boolean isWhatsAppActionButton(String value) {
        return "Reply".equals(value) || "Delete".equals(value) || "Forward".equals(value);
    }

    private static boolean isTabBarContainer(String className, String viewId) {
        return containsIgnoreCase(className, "BottomNavigationView")
                || containsIgnoreCase(className, "TabLayout")
                || containsIgnoreCase(className, "TabBar")
                || (containsIgnoreCase(viewId, "tab")
                    && (containsIgnoreCase(viewId, "bar")
                        || containsIgnoreCase(viewId, "navigation")))
                || containsIgnoreCase(viewId, "bottom_nav");
    }

    private static WhatsAppTreeState collectWhatsAppTreeState(AccessibilityNodeInfo root) {
        WhatsAppTreeState state = new WhatsAppTreeState();
        collectWhatsAppTreeState(root, state, 0, false);
        return state;
    }

    private static void collectWhatsAppTreeState(
            AccessibilityNodeInfo node, WhatsAppTreeState state, int depth, boolean insideTabBar) {
        if (node == null || depth > ACCESSIBILITY_TREE_MAX_DEPTH) return;

        String className = safeString(node.getClassName());
        String viewId = safeString(node.getViewIdResourceName());
        String text = safeString(node.getText());
        String desc = safeString(node.getContentDescription());
        boolean nodeInsideTabBar = insideTabBar || isTabBarContainer(className, viewId);

        if (node.isVisibleToUser()
                && (WHATSAPP_ACTION_MODE_BAR_ID.equals(viewId)
                    || isWhatsAppActionButton(text)
                    || isWhatsAppActionButton(desc))) {
            state.hasActionBarOverlay = true;
        }

        if (!text.trim().isEmpty()) {
            state.hasNonEmptyText = true;
        }

        if (node.isSelected() && !text.isEmpty()) {
            if (nodeInsideTabBar && state.selectedTabFromTabBar == null) {
                state.selectedTabFromTabBar = text;
            }
            if (state.firstSelectedText == null) {
                state.firstSelectedText = text;
            }
        }

        if (containsIgnoreCase(className, "EditText")) {
            state.hasEditText = true;
        }

        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                collectWhatsAppTreeState(child, state, depth + 1, nodeInsideTabBar);
            } finally {
                child.recycle();
            }
        }
    }

    private static boolean hasVisibleNodeByViewId(AccessibilityNodeInfo node, String viewId) {
        boolean found = false;
        List<AccessibilityNodeInfo> results = node.findAccessibilityNodeInfosByViewId(viewId);
        if (results == null) return false;

        for (AccessibilityNodeInfo result : results) {
            if (result == null) continue;
            try {
                if (result.isVisibleToUser()) found = true;
            } finally {
                result.recycle();
            }
        }
        return found;
    }

    private static String safeString(CharSequence value) {
        return value == null ? "" : value.toString();
    }

    private static boolean containsIgnoreCase(String value, String needle) {
        return value != null
                && needle != null
                && value.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }

    private static boolean startsWithIgnoreCase(String value, String prefix) {
        return value != null
                && prefix != null
                && value.regionMatches(true, 0, prefix, 0, prefix.length());
    }

}
