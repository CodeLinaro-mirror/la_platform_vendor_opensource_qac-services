/*
 * Copyright (c) Qualcomm Technologies, Inc. and/or its subsidiaries.
 * SPDX-License-Identifier: BSD-3-Clause-Clear
 */

package com.qualcomm.qaior.screen_understanding.impl.accessibility.dispatch;

import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.Locale;

/**
 * Owns the serial event thread, event routing, and trailing-capture scheduling.
 *
 * Accessibility event thread calls handleEvent; immediately posts work to eventThread
 * HandlerThread serialises all scroll/click/window logic; one thread.
 * Main looper schedules postDelayed for trailing capture
 * then re-dispatches back to eventThread for execution.
 */
public class EventDispatcher {

    private static final String TAG = "ScreenUnderstanding.EventDispatcher";

    /** WhatsApp specific capture filters. */
    private static final String WHATSAPP_PACKAGE = "com.whatsapp";
    private static final int WHATSAPP_TAB_ANCESTOR_MAX_HOPS = 10;

    /** Trailing delay = DISABLE_SCROLLING_MILLIS (500) + 100 ms buffer */
    private static final long TRAILING_DELAY_MS = ScrollTracker.DISABLE_SCROLLING_MILLIS + 100;

    private final HandlerThread eventThread;
    private final Handler eventHandler;
    private final Handler mainHandler;

    private final ScrollTracker scrollTracker;
    private final ClickDeduplicator clickDeduplicator;
    private final TypingDetector typingDetector;
    private final LongPressDetector longPressDetector;
    private final WindowTransitionHandler windowTransitionHandler;
    private final ContentChangedHandler contentChangedHandler;
    private final CaptureCallback captureCallback;

    private volatile String lastActivePackage = null;

    /** Controls whether window-transition events (STATE_CHANGED / WINDOWS_CHANGED) trigger
     *  a capture after debounce. False by default — click+scroll only. */
    private volatile boolean onWindowTransition = false;

    /**
     * Volatile prevents stale-read; the single-writer guarantee (eventThread) makes the
     * write-then-postDelayed sequence safe without additional locking.
     */
    private volatile Runnable trailingCaptureRunnable = null;

    public EventDispatcher(CaptureCallback captureCallback, RootNodeProvider rootNodeProvider) {
        this.captureCallback = captureCallback;
        this.scrollTracker = new ScrollTracker();
        this.clickDeduplicator = new ClickDeduplicator();
        this.typingDetector = new TypingDetector();
        this.longPressDetector = new LongPressDetector();

        eventThread = new HandlerThread("EventDispatcher");
        eventThread.start();
        eventHandler = new Handler(eventThread.getLooper());
        mainHandler = new Handler(Looper.getMainLooper());
        windowTransitionHandler = new WindowTransitionHandler(eventHandler, captureCallback);
        contentChangedHandler = new ContentChangedHandler(
                mainHandler, rootNodeProvider, scrollTracker,
                windowTransitionHandler, typingDetector, longPressDetector,
                captureCallback, this::cancelTrailingCapture);
    }

    /** Forward screen dimensions to ScrollTracker for the 70%-viewport gate. */
    public void setScreenSize(int width, int height) {
        scrollTracker.setScreenSize(width, height);
    }

    /** Sets the onWindowTransition capture policy.
     *  Must only be called when no session is running. */
    public void setOnWindowTransition(boolean value) {
        onWindowTransition = value;
    }

    /** Sets the RENDER_SETTLE_MAX_MS.
     *  Must only be called when no session is running. */
    public void setRenderSettleMaxMs(long value) {
        windowTransitionHandler.setRenderSettleMaxMs(value);
    }

    /** Sets the Long Press capture policy.
     *  Must only be called when no session is running. */
    public void setLongPressConfig(LongPressDetector.Config config) {
        longPressDetector.setConfig(config);
    }

    /**
    * Updates package-scoped dispatcher state before service-level package filters
    * can drop launcher/system/disabled-app events.
    */
    public void handlePackageChange(final String appName) {
        if (appName == null) return;

        if (lastActivePackage != null && !lastActivePackage.equals(appName)) {
            cancelTrailingCapture();
        }
        eventHandler.post(() -> updateActivePackage(appName));
    }

    private void updateActivePackage(String appName) {
        if (lastActivePackage != null && !lastActivePackage.equals(appName)) {
            cancelTrailingCapture();
            scrollTracker.resetScrollSession();
        }
        lastActivePackage = appName;
    }

    /**
     * Entry point from onAccessibilityEvent.
     *
     * TEXT_CHANGED and TEXT_SELECTION_CHANGED are handled synchronously.
     * TYPE_VIEW_FOCUSED and all other events are
     * forwarded to the serial event thread. The caller must pass an event copy obtained via
     * AccessibilityEvent.obtain(event) — the original may be recycled by the system
     * as soon as onAccessibilityEvent returns.
     */
    public void handleEvent(final AccessibilityEvent event, final String routedPackage) {
        if (event == null) return;

        final int eventType = event.getEventType();
        final long timestampMs = eventWallClockMs(event);
        final String appName = routedPackage;

        if (eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED) {
            longPressDetector.markLongPress(System.currentTimeMillis());
            Log.d(TAG, "[DISPATCH_EVENT_DROP] type=TYPE_VIEW_LONG_CLICKED reason=long_press_window_started");
            event.recycle();
            return;
        }

        // TYPE_VIEW_TEXT_CHANGED and TYPE_VIEW_TEXT_SELECTION_CHANGED are always typing events.
        // Update the typing timestamp synchronously (volatile write visible to event thread)
        // and skip posting — they never trigger a capture.
        if (eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                || eventType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED) {
            typingDetector.markTypingNow(eventType);
            event.recycle();
            return;
        }

        // Extract click coordinates synchronously here on the accessibility callback thread,
        // before the source view can detach (e.g. during back-navigation).
        final String preExtractedClickTag;
        final boolean isWhatsAppBottomTabClick;
        if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            String clickTag = "";
            boolean bottomTabClick = false;
            AccessibilityNodeInfo source = event.getSource();
            if (source != null) {
                try {
                    Rect rect = new Rect();
                    source.getBoundsInScreen(rect);
                    clickTag = rect.isEmpty() ? "" : "x=" + rect.centerX() + ",y=" + rect.centerY();
                    bottomTabClick = isWhatsAppPackage(appName)
                            && isDescendantOfWhatsAppTabBar(source);
                } finally {
                    source.recycle();
                }
            }
            preExtractedClickTag = clickTag;
            isWhatsAppBottomTabClick = bottomTabClick;
            final long tapWallClock = timestampMs;
            final long deliveryLatencyMs = System.currentTimeMillis() - tapWallClock;
            Log.i(TAG, "[TAP_LATENCY] tap_time_ms=" + tapWallClock
                    + " service_received_ms=" + System.currentTimeMillis()
                    + " delivery_latency_ms=" + deliveryLatencyMs);
        } else {
            preExtractedClickTag = null;
            isWhatsAppBottomTabClick = false;
        }

        eventHandler.post(() -> {
            try {
                dispatchOnEventThread(event, eventType, appName, timestampMs, preExtractedClickTag, isWhatsAppBottomTabClick);
            } finally {
                event.recycle();
            }
        });
    }

    // -------------------------------------------------------------------------
    // Private — runs on eventThread
    // -------------------------------------------------------------------------

    private void dispatchOnEventThread(AccessibilityEvent event, int eventType,
            String appName, long timestampMs, String preExtractedClickTag, boolean isWhatsAppBottomTabClick) {

        // Typing detection
        // Step 1: If this event's source has inputType != 0, update the typing timestamp.
        //         and drop it. This matches Cogentic's pre-click typing-event gate.
        if (typingDetector.checkAndUpdateIfTyping(event)) {
            Log.v(TAG, "[DISPATCH_EVENT_DROP] Typing event detected (type=" + eventType + "); suppressing capture.");
            return;
        }

        // WhatsApp can emit window changes while recent typing is still active.
        // Re-arm the click gate before typing suppression so the next real tap is
        // not treated as a duplicate.
        if (isWhatsAppPackage(appName)
                && (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    || eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED)) {
            clickDeduplicator.reset();
        }

        // Step 2: If the user was recently typing, allow scroll/click through but drop everything else.
        if (typingDetector.isUserTyping()
                && eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED
                && eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) {
            Log.v(TAG, "[DISPATCH_EVENT_DROP] Event " + eventType + " dropped: user is typing.");
            return;
        }
        // Step 3: TYPE_VIEW_FOCUSED never triggers a capture even when not a typing event.
        if (eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED) {
            Log.v(TAG, "[DISPATCH_EVENT_DROP] type=TYPE_VIEW_FOCUSED reason=never_captures");
            return;
        }

        updateActivePackage(appName);

        if (longPressDetector.shouldSuppressWindowEvent(eventType, appName)) {
            longPressDetector.refreshLongPressWindow();
            Log.d(TAG, "[DISPATCH_EVENT_DROP] type=" + eventType
                    + " reason=long_press_overlay_window");
            return;
        }

        // Mark UI as changed for window-transition stability tracking.
        if (eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                || eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                || eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            windowTransitionHandler.markUiChanged();
        }

        // Event filter during active scroll:
        //   - TYPE_VIEW_SCROLLED → always passes
        //   - TYPE_VIEW_CLICKED  → passes, but resets scroll session first
        //   - all others         → dropped while user is scrolling
        if (eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED
                && scrollTracker.isUserScrolling()) {
            if (eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) {
                // A window transition arriving mid-scroll means the preceding scroll was
                // rendering-induced (layout shift / reflow), not a real user scroll — a real
                // scroll always stops before navigation completes. Still arm the render-settle
                // window (and clear scroll state) before dropping, so the destination screen's
                // settling scrolls are suppressed.
                if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                    cancelTrailingCapture();
                    scrollTracker.resetScrollSession();
                    windowTransitionHandler.markTransition();
                }
                Log.v(TAG, "[DISPATCH_EVENT_DROP] Dropping event " + eventType + " during active scroll");
                return;
            } else {
                // Click-during-scroll: clear scroll timing so trailing guard fires correctly.
                scrollTracker.resetScrollSession();
            }
        }

        switch (eventType) {
            case AccessibilityEvent.TYPE_VIEW_SCROLLED: {

                boolean inSettleOrTransition =
                        windowTransitionHandler.isWaitingEvent() ||
                        windowTransitionHandler.isInExtendedSettleWindow();
                if (inSettleOrTransition) {
                    scrollTracker.markScrolling();
                    Log.d(TAG, "[DISPATCH_CAPTURE_SKIP] type=scroll reason=transition_or_render_settle");
                    break;
                }

                // Reset click gate on every scroll.
                clickDeduplicator.reset();
                ScrollTracker.ScrollCaptureDecision decision = scrollTracker.evaluateCapture(event);
                for (ScrollTracker.CaptureRequest request : decision.preCaptureRequests()) {
                    captureCallback.onCapture(appName, eventType, request.timestampMs, request.tag);
                }
                if (decision.captureCurrent()) {
                    captureCallback.onCapture(appName, eventType, timestampMs, decision.currentTag());
                    scrollTracker.updateAllAfterCapture();
                }

                // Suppressed scrolls still update scroll-idle state, so they must also
                // re-arm the final scroll capture timer.
                scheduleTrailingCapture(appName);
                break;
            }

            case AccessibilityEvent.TYPE_VIEW_CLICKED: {
                longPressDetector.clearLongPressWindow();
                // A click may start a navigation/render transition that only emits
                // TYPE_WINDOW_CONTENT_CHANGED or post-click scroll events. Arm the same
                // render-settle guard used by window transitions before click gating, matching
                // Cogentic MR193.
                windowTransitionHandler.markTransition();

                if (typingDetector.isUserActivelyTyping()) {
                    Log.d(TAG, "[DISPATCH_CAPTURE_SKIP] type=click reason=actively_typing");
                    break;
                }

                // WhatsApp tab taps switch top-level screens. The immediate click frame
                // can still show the previous tab, so skip this click and let the
                // settled window path handle the destination screen when enabled.
                if (isWhatsAppBottomTabClick) {
                    clickDeduplicator.reset();
                    Log.d(TAG, "[DISPATCH_CAPTURE_SKIP] type=click reason=whatsapp_bottom_tab");
                    break;
                }

                if (clickDeduplicator.checkAndConsume()) {
                    String tag = preExtractedClickTag != null ? preExtractedClickTag : "";
                    if (tag.isEmpty()) {
                        // Source detached — capture without coordinates rather than drop.
                        Log.d(TAG, "[DISPATCH_CAPTURE] type=click no_coordinates");
                    }
                    Log.v(TAG, "tag " + tag);
                    captureCallback.onCapture(appName, eventType, timestampMs, tag);
                }
                break;
            }

            case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED: {
                cancelTrailingCapture();
                windowTransitionHandler.markTransition();
                contentChangedHandler.updateUiScreenChangeTs();
                windowTransitionHandler.startOrResetDebounce(
                        appName, eventType,
                        clickDeduplicator::reset,
                        scrollTracker::resetScrollSession, onWindowTransition);
                break;
            }

            case AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED: {
                // Light handling: re-arm click gate; then start the animation-wait debounce.
                clickDeduplicator.reset();
                // Content-changed captures are a window-transition capture — only run the
                // stability poll when the policy allows it. Under the default
                // (onWindowTransition=false, click+scroll only) these must be suppressed.
                // clickDeduplicator.reset() stays unconditional.
                if (onWindowTransition) {
                    contentChangedHandler.check(appName, timestampMs, event);
                }
                break;
            }

            case AccessibilityEvent.TYPE_WINDOWS_CHANGED: {
                cancelTrailingCapture();
                windowTransitionHandler.markTransition();
                contentChangedHandler.updateUiScreenChangeTs();
                windowTransitionHandler.startOrResetDebounce(
                        appName, eventType,
                        clickDeduplicator::reset,
                        scrollTracker::resetScrollSession, onWindowTransition);
                break;
            }

            default:
                break;
        }
    }

    // -------------------------------------------------------------------------
    // Trailing capture
    // -------------------------------------------------------------------------

    private void scheduleTrailingCapture(String appName) {
        cancelTrailingCapture();
        Log.d(TAG, "[DISPATCH_TIMER_START] type=trailing_capture delay_ms=" + TRAILING_DELAY_MS +
        " app=" + appName);
        Runnable runnable = () -> eventHandler.post(() -> {
            if (!scrollTracker.isUserScrolling() && !windowTransitionHandler.isWaitingEvent()
                && !windowTransitionHandler.isInExtendedSettleWindow()
                && !contentChangedHandler.isWithinRecentCaptureDebounce()) {
                Log.d(TAG, "[DISPATCH_TIMER_FIRE] type=trailing_capture result=capture");
                // Build the final-scroll tag in ScrollTracker so trailing captures use
                // the same structured hint format as immediate scroll captures.
                captureCallback.onCapture(appName, AccessibilityEvent.TYPE_VIEW_SCROLLED,
                        System.currentTimeMillis(), scrollTracker.buildFinalScrollTag());
            } else {
                Log.d(TAG, "[DISPATCH_CAPTURE_SKIP] type=trailing_capture reason=" +
                (scrollTracker.isUserScrolling() ? "still_scrolling" :
                windowTransitionHandler.isWaitingEvent() ? "window_transition" :
                windowTransitionHandler.isInExtendedSettleWindow() ? "render_settle" :
                "recent_capture"));
            }
        });
        trailingCaptureRunnable = runnable;
        mainHandler.postDelayed(runnable, TRAILING_DELAY_MS);
    }

    /**
     * Cancels any pending trailing capture immediately.
     * removeCallbacks is safe to call from any thread.
     */
    public void cancelTrailingCapture() {
        Runnable pending = trailingCaptureRunnable;
        if (pending != null) {
            Log.d(TAG, "[DISPATCH_TIMER_CANCEL] type=trailing_capture");
            mainHandler.removeCallbacks(pending);
            trailingCaptureRunnable = null;
        }
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    /**
     * Resets all event-handling state. Safe to call from any thread.
     * The trailing-capture cancellation is immediate; the scroll/click state reset is async.
     */
    public void reset() {
        cancelTrailingCapture(); // immediate
        windowTransitionHandler.reset(); // immediate
        contentChangedHandler.reset(); // immediate
        eventHandler.post(() -> {
            scrollTracker.reset();
            clickDeduplicator.reset();
            typingDetector.reset();
            longPressDetector.reset();
            lastActivePackage = null;
        });
    }

    /**
     * Cancels pending callbacks and shuts down the event thread.
     * Must be called from onDestroy() before super.onDestroy().
     */
    public void shutdown() {
        cancelTrailingCapture();
        windowTransitionHandler.cancelDebounce();
        eventThread.quitSafely();
    }

    private static long eventWallClockMs(AccessibilityEvent event) {
        long eventTimeMs = event.getEventTime();
        if (eventTimeMs <= 0L) {
            return System.currentTimeMillis();
        }
        return eventTimeMs + (System.currentTimeMillis() - SystemClock.uptimeMillis());
    }

    // -------------------------------------------------------------------------
    // WhatsApp specific helper functions
    // -------------------------------------------------------------------------

    private static boolean isWhatsAppPackage(String packageName) {
        if (packageName == null) return false;
        int separator = packageName.indexOf('/');
        String normalized = separator >= 0 ? packageName.substring(0, separator) : packageName;
        return WHATSAPP_PACKAGE.equalsIgnoreCase(normalized.trim());
    }

    private static boolean isDescendantOfWhatsAppTabBar(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo current = node;
        for (int hops = 0; current != null && hops < WHATSAPP_TAB_ANCESTOR_MAX_HOPS; hops++) {
            AccessibilityNodeInfo parent = current.getParent();
            if (parent == null) {
                if (current != node) current.recycle();
                return false;
            }

            boolean parentIsTabBar = isWhatsAppTabBarContainer(parent);
            if (current != node) current.recycle();
            if (parentIsTabBar) {
                parent.recycle();
                return true;
            }
            current = parent;
        }

        if (current != null && current != node) current.recycle();
        return false;
    }

    private static boolean isWhatsAppTabBarContainer(AccessibilityNodeInfo node) {
        String className = safeString(node.getClassName());
        String viewId = safeString(node.getViewIdResourceName());
        return containsIgnoreCase(className, "BottomNavigationView")
                || containsIgnoreCase(className, "TabLayout")
                || containsIgnoreCase(className, "TabBar")
                || (containsIgnoreCase(viewId, "tab")
                    && (containsIgnoreCase(viewId, "bar")
                        || containsIgnoreCase(viewId, "navigation")))
                || containsIgnoreCase(viewId, "bottom_nav");
    }

    private static String safeString(CharSequence value) {
        return value == null ? "" : value.toString();
    }

    private static boolean containsIgnoreCase(String value, String needle) {
        return value != null
                && needle != null
                && value.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }
}
