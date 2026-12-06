package com.membershipflow.collect.service;

import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.stereotype.Component;

@Component
public class CollectRetryPolicy {

    private static final int MAX_CAUSE_DEPTH = 10;

    private final List<Duration> delays;

    @Autowired
    public CollectRetryPolicy(@Value("${collect.network-retry-delays}") String delays) {
        this(parse(delays));
    }

    CollectRetryPolicy(List<Duration> delays) {
        this.delays = List.copyOf(delays);
    }

    public List<Duration> delays() {
        return delays;
    }

    public boolean await(Duration delay) {
        try {
            Thread.sleep(delay.toMillis());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public static Optional<Throwable> networkCause(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof UnknownHostException
                    || current instanceof SocketTimeoutException
                    || current instanceof SocketException) {
                return Optional.of(current);
            }
            current = current.getCause();
        }
        return Optional.empty();
    }

    static List<Duration> parse(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(token -> !token.isEmpty())
                .map(DurationStyle::detectAndParse)
                .toList();
    }
}
