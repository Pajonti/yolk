package eu.pajonti.yolk.shared;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ReDoS-safe regex execution wrapper with strict wall-clock deadline (default 5s, REQ-02-03).
 */
public final class SafeRegexMatcher {

    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    public static final class RegexTimeoutException extends RuntimeException {
        public RegexTimeoutException(String message) {
            super(message);
        }
    }

    private SafeRegexMatcher() {}

    public static Map<String, String> matchNamedGroups(String regex, String input, Duration timeout) {
        if (regex == null || regex.isBlank() || input == null) {
            return Map.of();
        }
        Pattern pattern = Pattern.compile(regex, Pattern.UNICODE_CASE);
        long deadline = System.nanoTime() + (timeout == null ? DEFAULT_TIMEOUT : timeout).toNanos();
        Matcher matcher = pattern.matcher(new DeadlineCharSequence(input, deadline));
        if (!matcher.find()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : pattern.namedGroups().entrySet()) {
            String value = matcher.group(entry.getValue());
            if (value != null && !value.isBlank()) {
                result.put(entry.getKey(), value.trim());
            }
        }
        return result;
    }

    public static boolean matches(String regex, String input, Duration timeout) {
        Pattern pattern = Pattern.compile(regex, Pattern.UNICODE_CASE);
        long deadline = System.nanoTime() + (timeout == null ? DEFAULT_TIMEOUT : timeout).toNanos();
        return pattern.matcher(new DeadlineCharSequence(input, deadline)).find();
    }

    private record DeadlineCharSequence(CharSequence delegate, long deadlineNanos) implements CharSequence {
        @Override
        public int length() {
            return delegate.length();
        }

        @Override
        public char charAt(int index) {
            if (System.nanoTime() > deadlineNanos) {
                throw new RegexTimeoutException("Regex evaluation exceeded safety timeout");
            }
            return delegate.charAt(index);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            if (System.nanoTime() > deadlineNanos) {
                throw new RegexTimeoutException("Regex evaluation exceeded safety timeout");
            }
            return new DeadlineCharSequence(delegate.subSequence(start, end), deadlineNanos);
        }

        @Override
        public String toString() {
            return delegate.toString();
        }
    }
}
