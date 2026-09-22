/*
 * Copyright (c) Qualcomm Technologies, Inc. and/or its subsidiaries.
 * SPDX-License-Identifier: BSD-3-Clause-Clear
 */

package com.qualcomm.qaior.screen_understanding.impl.accessibility.dispatch;

import android.view.accessibility.AccessibilityEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

class LongPressDetector {
    static final long DISABLE_LONG_PRESS_MILLIS = 2000L;

    private volatile long latestLongPressTime = 0L;
    private volatile Config config = Config.defaultConfig();

    void setConfig(Config config) {
        this.config = config != null ? config : Config.defaultConfig();
    }

    void markLongPress(long eventTimestampMs) {
        latestLongPressTime = eventTimestampMs != 0L ? eventTimestampMs : System.currentTimeMillis();
    }

    boolean shouldSuppressWindowEvent(int eventType, String packageName) {
        return isWithinLongPressWindow() && config.appliesTo(packageName) &&
                (eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                        eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                        eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
    }

    boolean isWithinLongPressWindow() {
        return latestLongPressTime != 0L &&
                System.currentTimeMillis() <= latestLongPressTime + DISABLE_LONG_PRESS_MILLIS;
    }

    void refreshLongPressWindow() {
        if (latestLongPressTime != 0L) {
            latestLongPressTime = System.currentTimeMillis();
        }
    }

    void clearLongPressWindow() {
        latestLongPressTime = 0L;
    }

    void reset() {
        latestLongPressTime = 0L;
    }

    static final class Config {
        private final List<String> apps;

        private Config(List<String> apps) {
            this.apps = Collections.unmodifiableList(new ArrayList<>(apps));
        }

        static Config defaultConfig() {
            return new Config(Collections.emptyList());
        }

        static Config fromApps(List<String> apps) {
            return new Config(apps != null ? apps : Collections.emptyList());
        }

        boolean appliesTo(String packageName) {
            if (apps.isEmpty()) return true;
            if (packageName == null || packageName.trim().isEmpty()) return false;

            String pkg = packageName.trim().toLowerCase(Locale.ROOT);
            for (String app : apps) {
                String rule = app.trim().toLowerCase(Locale.ROOT);
                if (!rule.isEmpty() && (pkg.equals(rule) || pkg.startsWith(rule))) {
                    return true;
                }
            }
            return false;
        }
    }
}
