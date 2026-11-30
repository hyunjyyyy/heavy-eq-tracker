package io.github.hyunjyyyy.heavyeqtracker.location.latest;

import io.github.hyunjyyyy.heavyeqtracker.location.store.LocationEventRepository;
import io.github.hyunjyyyy.heavyeqtracker.location.LocationEvent;

import io.github.hyunjyyyy.heavyeqtracker.equipment.EquipmentRepository;
import io.github.hyunjyyyy.heavyeqtracker.site.EquipmentSiteAssignment;
import io.github.hyunjyyyy.heavyeqtracker.site.EquipmentSiteAssignmentRepository;
import io.github.hyunjyyyy.heavyeqtracker.site.Site;
import io.github.hyunjyyyy.heavyeqtracker.site.SiteContext;
import io.github.hyunjyyyy.heavyeqtracker.site.SiteRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
public class LatestLocationRebuilder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LatestLocationRebuilder.class);
    private static final Duration WINDOW = Duration.ofHours(24);     // loc: TTL과 같게. 더 오래된 장비는 유령이 된다
    private static final String LEGACY_FLEET_KEY = "fleet";          // #30 전의 현장 구분 없는 키

    private final EquipmentRepository equipmentRepository;
    private final LocationEventRepository eventRepository;
    private final LatestLocationCache cache;
    private final StringRedisTemplate redis;
    private final EquipmentSiteAssignmentRepository assignments;
    private final SiteRepository sites;

    public LatestLocationRebuilder(EquipmentRepository equipmentRepository, LocationEventRepository eventRepository,
                                   LatestLocationCache cache, StringRedisTemplate redis,
                                   EquipmentSiteAssignmentRepository assignments, SiteRepository sites) {
        this.equipmentRepository = equipmentRepository;
        this.eventRepository = eventRepository;
        this.assignments = assignments;
        this.sites = sites;
        this.cache = cache;
        this.redis = redis;
    }

    @Override
    public void run(ApplicationArguments args) {
        rebuild();
    }

    /* Redis는 DB 사본이라 비면 여기서 다시 채운다. put이 recordedAt을 비교하므로 컨슈머의 실시간 갱신과 겹쳐도
       옛 값이 새 값을 덮지 않는다. 장비마다 1번씩 묻는다(장비 수천 대로 기동이 느려지면 한 번에 묻는 쿼리로).
       지금 배정(열린 배정)의 위치만 넣는다. 옮겨 간 뒤 새 현장에서 아직 보고가 없는 장비는 마지막 위치가
       옛 현장 것이라, 그대로 넣으면 이동 때 뺀 fleet:{옛 현장}에 되살아난다. */
    public int rebuild() {
        redis.delete(LEGACY_FLEET_KEY);
        Map<Long, EquipmentSiteAssignment> open = assignments.findAllByAssignedToIsNull().stream()
                .collect(Collectors.toMap(EquipmentSiteAssignment::getEquipmentId, Function.identity()));
        pruneFleets(open);
        Instant since = Instant.now().minus(WINDOW);
        List<LocationEvent> latest = SiteContext.call(SiteContext.ROOT, () -> equipmentRepository.findAll().stream()
                .map(eq -> eventRepository.findFirstByEquipmentIdOrderByRecordedAtDesc(eq.getId()))
                .flatMap(Optional::stream)
                .filter(e -> !e.getRecordedAt().isBefore(since))
                .filter(e -> {
                    EquipmentSiteAssignment a = open.get(e.getEquipment().getId());
                    return a != null && a.covers(e.getSiteId(), e.getRecordedAt());
                })
                .toList());
        latest.forEach(e -> cache.put(LatestLocation.from(e)));
        log.info("latest-location cache rebuilt: {} equipment since {}", latest.size(), since);
        return latest.size();
    }

    /* fleet:{현장}에서 지금 그 현장 소속이 아닌 장비를 뺀다. 빼는 곳이 이동 이벤트의 커밋 뒤 한 번뿐이라,
       그때 Redis가 실패했거나 예전 코드가 되살려 놓은 멤버는 여기서만 정리된다.
       배정을 읽은 뒤 이동한 장비는 새 현장에서 잠깐 빠질 수 있지만 다음 보고가 다시 넣는다. */
    private void pruneFleets(Map<Long, EquipmentSiteAssignment> open) {
        for (Site site : sites.findAll()) {
            String key = LatestLocationCache.fleetKey(site.getId());
            Set<String> members = redis.opsForZSet().range(key, 0, -1);
            if (members == null) {
                continue;
            }
            Object[] strangers = members.stream()
                    .filter(m -> {
                        EquipmentSiteAssignment a = open.get(Long.valueOf(m));
                        return a == null || !a.getSiteId().equals(site.getId());
                    })
                    .toArray();
            if (strangers.length > 0) {
                redis.opsForZSet().remove(key, strangers);
                log.info("fleet pruned: site={} removed={}", site.getId(), strangers.length);
            }
        }
    }
}
