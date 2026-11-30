package io.github.hyunjyyyy.heavyeqtracker.location.latest;

import io.github.hyunjyyyy.heavyeqtracker.location.FixType;
import io.github.hyunjyyyy.heavyeqtracker.location.store.LocationEventRepository;

import io.github.hyunjyyyy.heavyeqtracker.IntegrationTest;
import io.github.hyunjyyyy.heavyeqtracker.site.EquipmentMoveService;
import io.github.hyunjyyyy.heavyeqtracker.site.Site;
import io.github.hyunjyyyy.heavyeqtracker.site.SiteRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class LatestLocationRebuilderIT extends IntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired LocationEventRepository events;
    @Autowired LatestLocationCache cache;
    @Autowired LatestLocationRebuilder rebuilder;
    @Autowired StringRedisTemplate redis;
    @Autowired SiteRepository siteRepository;
    @Autowired EquipmentMoveService moveService;

    @Test
    void rebuildRestoresCacheAndSiteFleetAfterRedisLoss() throws Exception {
        Long id = newEquipment();
        String key = report(id, Instant.now());
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(200))
                .until(() -> events.findByIdempotencyKey(key).isPresent() && cache.get(id).isPresent());

        flushRedis();
        redis.opsForGeo().add("fleet", new Point(126.978, 37.5665), "999");   // #30 전에 남은 옛 키
        assertThat(cache.get(id)).isEmpty();

        assertThat(rebuilder.rebuild()).isEqualTo(1);

        assertThat(cache.get(id)).get().extracting(LatestLocation::siteId).isEqualTo(1L);
        assertThat(redis.opsForGeo().position(LatestLocationCache.fleetKey(1L), String.valueOf(id)).get(0)).isNotNull();
        assertThat(redis.hasKey("fleet")).isFalse();
    }

    @Test
    void equipmentSilentForMoreThan24HoursIsNotRebuilt() throws Exception {
        Long id = newEquipment();
        String key = report(id, Instant.now().minus(Duration.ofHours(25)));
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(200))
                .until(() -> events.findByIdempotencyKey(key).isPresent());

        flushRedis();
        assertThat(rebuilder.rebuild()).isZero();
        assertThat(cache.get(id)).isEmpty();
    }

    @Test
    void movedEquipmentIsNotRevivedInOldSiteFleet() throws Exception {
        long siteB = siteRepository.save(new Site("test-site-b")).getId();
        Long id = newEquipment();
        String key = report(id, Instant.now());
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(200))
                .until(() -> events.findByIdempotencyKey(key).isPresent() && cache.get(id).isPresent());
        moveService.move(1L, id, siteB);
        String fleetA = LatestLocationCache.fleetKey(1L);
        await().atMost(Duration.ofSeconds(5)).until(() -> position(fleetA, id) == null);

        /* 새 현장에서 아직 보고가 없어 마지막 위치는 옛 현장 것이다 */
        flushRedis();
        assertThat(rebuilder.rebuild()).isZero();
        assertThat(position(fleetA, id)).isNull();

        /* 옛 현장 경로로 조회하면 이력은 보이지만(캐시 미스 → DB) 캐시·fleet에는 넣지 않는다 */
        mvc.perform(get("/api/v1/sites/1/equipment/{id}/latest", id)).andExpect(status().isOk());
        assertThat(cache.get(id)).isEmpty();
        assertThat(position(fleetA, id)).isNull();

        /* 이미 남아 있는 멤버(이동 때 ZREM 실패 등)는 재구성이 뺀다 */
        redis.opsForGeo().add(fleetA, new Point(126.978, 37.5665), String.valueOf(id));
        redis.opsForGeo().add(fleetA, new Point(126.978, 37.5665), "not-an-id");   // 숫자가 아니어도 기동이 죽지 않는다
        Long stayer = newEquipment();
        redis.opsForGeo().add(fleetA, new Point(126.978, 37.5665), String.valueOf(stayer));
        rebuilder.rebuild();
        assertThat(position(fleetA, id)).isNull();
        assertThat(redis.opsForZSet().score(fleetA, "not-an-id")).isNull();
        assertThat(redis.opsForZSet().score(fleetA, String.valueOf(stayer))).isNotNull();   // 이 현장 소속은 그대로
    }

    private Point position(String fleetKey, Long id) {
        return redis.opsForGeo().position(fleetKey, String.valueOf(id)).get(0);
    }

    private void flushRedis() {
        try (RedisConnection c = redis.getRequiredConnectionFactory().getConnection()) {
            c.serverCommands().flushAll();
        }
    }

    private String report(Long id, Instant recordedAt) throws Exception {
        String key = UUID.randomUUID().toString();
        String body = """
                {"equipmentId": %d, "lat": 37.5665, "lon": 126.9780,
                 "fixType": "SINGLE", "horizontalAccuracyM": 3.0, "recordedAt": "%s"}
                """.formatted(id, recordedAt);
        mvc.perform(post("/api/v1/locations")
                        .header("Idempotency-Key", key)
                        .header("X-Equipment-Id", id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isAccepted());
        return key;
    }
}
