package io.labs64.paymentgateway.exception;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Diagnostic locations and exception types without exception messages or payloads. */
public final class SafeExceptionDetails {
    private static final int MAX_CAUSES = 8;
    private static final int MAX_FRAMES = 20;

    private SafeExceptionDetails() { }

    public static String describe(final Throwable failure) {
        final StringBuilder result = new StringBuilder();
        final Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = failure;
        int causes = 0;
        while (current != null && causes++ < MAX_CAUSES && seen.add(current)) {
            if (result.length() > 0) {
                result.append(" | causedBy=");
            }
            result.append(current.getClass().getName());
            int frames = 0;
            for (StackTraceElement frame : current.getStackTrace()) {
                final String name = frame.getClassName();
                final String method = frame.getMethodName();
                if (name.startsWith("io.labs64.paymentgateway.")
                        && name.matches("[A-Za-z0-9_.$]+") && method.matches("[A-Za-z0-9_$<>]+")
                        && name.length() <= 200 && method.length() <= 100) {
                    result.append(" at ").append(name).append('.').append(method)
                            .append(':').append(frame.getLineNumber());
                    if (++frames == MAX_FRAMES) {
                        break;
                    }
                }
            }
            current = current.getCause();
        }
        return result.toString();
    }
}
