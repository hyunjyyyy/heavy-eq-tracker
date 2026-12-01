package io.github.hyunjyyyy.heavyeqtracker.location.ingest;

import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@ConfigurationProperties("tracker.ingest")
@Validated
public record IngestProperties(@NotNull @DurationMin(seconds = 0) Duration maxFutureSkew) {
}
