package io.github.hyunjyyyy.heavyeqtracker.location.ingest;

import io.github.hyunjyyyy.heavyeqtracker.common.UnprocessableException;

import java.time.Duration;
import java.time.Instant;

public class RecordedAtInFutureException extends UnprocessableException {
    public RecordedAtInFutureException(Instant recordedAt, Duration allowed) {
        super("recordedAt " + recordedAt + " is more than " + allowed.toSeconds() + "s ahead of server time");
    }
}
