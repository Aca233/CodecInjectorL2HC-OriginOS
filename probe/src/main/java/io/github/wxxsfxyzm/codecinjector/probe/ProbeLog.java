// 作者：极昼D
package io.github.wxxsfxyzm.codecinjector.probe;

import android.util.Log;

/** 全量探测模块统一日志出口（tag: CodecInjectorProbe）。 */
final class ProbeLog {
    static final String TAG = "CodecInjectorProbe";
    private static volatile String process = "unknown";

    private ProbeLog() {
    }

    static void setProcess(String name) {
        if (name != null && !name.isEmpty()) process = name;
    }

    static String process() {
        return process;
    }

    static void info(String message) {
        try {
            Log.i(TAG, "stage=probe process=" + process + " " + message);
        } catch (Throwable ignored) {
        }
    }

    static void error(String message) {
        try {
            Log.e(TAG, "stage=probe process=" + process + " " + message);
        } catch (Throwable ignored) {
        }
    }
}