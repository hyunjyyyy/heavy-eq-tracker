package io.github.hyunjyyyy.heavyeqtracker.location.latest;

import io.github.hyunjyyyy.heavyeqtracker.equipment.Equipment;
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
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class LatestLocationRebuilder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LatestLocationRebuilder.class);
    private static final Duration WINDOW = Duration.ofHours(24);     // loc: TTL과 같게. 더 오래된 장비는 유령이 된다
    private static final String LEGACY_FLEET_KEY = "fleet";          // #30 전의 현장 구분 없는 키

    private final EquipmentRepository equipmentRepository;
    private final LatestLocationFiller filler;
    private final StringRedisTemplate redis;
    private final EquipmentSiteAssignmentRepository assignments;
    private final SiteRepository sites;

    public LatestLocationRebuilder(EquipmentRepository equipmentRepository, LatestLocationFiller filler,
                                   StringRedisTemplate redis,
                                   EquipmentSiteAssignmentRepository assignments, SiteRepository sites) {
        this.equipmentRepository = equipmentRepository;
        this.filler = filler;
        this.redis = redis;
        this.assignments = assignments;
        this.sites = sites;
    }

    @Override
    public void run(ApplicationArguments args) {
        rebuild();
    }

    /* Redis는 DB 사본이라 비면 여기서 다시 채운다. put이 recordedAt을 비교하므로 컨슈머의 실시간 갱신과 겹쳐도
       옛 값이 새 값을 덮지 않는다. 장비마다 1번씩 묻는다(장비 수천 대로 기동이 느려지면 한 번에 묻는 쿼리로).
       지금 배정(열린 배정)의 위치만 넣는다. 옮겨 간 뒤 새 현장에서 아직 보고가 없는 장비는 마지막 위치가
       옛 현장 것이라, 그대로 넣으면 이동 때 뺀 fleet:{옛 현장}에 되살아난다.
       기동 중에도 이동 API와 컨슈머는 돌고 있다. 장비마다 잠금 안에서 배정을 보고 넣는다(LatestLocationFiller). */
    public int rebuild() {
        redis.delete(LEGACY_FLEET_KEY);
        pruneFleets();
        Instant since = Instant.now().minus(WINDOW);
        List<Long> ids = equipmentRepository.findAll().stream().map(Equipment::getId).toList();
        int filled = 0;
        for (Long id : ids) {
            if (SiteContext.call(SiteContext.ROOT, () -> filler.fillIfCurrent(id, since))) {
                filled++;
            }
        }
        log.info("latest-location cache rebuilt: {} equipment since {}", filled, since);
        return filled;
    }

    /* fleet:{현장}에서 지금 그 현장 소속이 아닌 장비를 뺀다. 빼는 곳이 이동 이벤트의 커밋 뒤 한 번뿐이라,
       그때 Redis가 실패했거나 예전 코드가 되살려 놓은 멤버는 여기서만 정리된다.
       한 번에 읽은 배정은 후보를 고르는 데만 쓴다. 읽은 뒤 옮겨 온 장비를 새 현장에서 빼지 않게,
       실제로 뺄지는 장비 잠금 안에서 다시 본다. */
    private void pruneFleets() {
        Map<Long, Long> siteOf = assignments.findAllByAssignedToIsNull().stream()
                .collect(Collectors.toMap(EquipmentSiteAssignment::getEquipmentId, EquipmentSiteAssignment::getSiteId));
        for (Site site : sites.findAll()) {
            String key = LatestLocationCache.fleetKey(site.getId());
            Set<String> members = redis.opsForZSet().range(key, 0, -1);
            if (members == null) {
                continue;
            }
            int removed = 0;
            for (String member : members) {
                Long equipmentId = parse(member);
                if (equipmentId == null) {
                    redis.opsForZSet().remove(key, member);   // 앱이 넣은 멤버는 전부 장비 id다
                    removed++;
                } else if (!site.getId().equals(siteOf.get(equipmentId))
                        && filler.removeFromFleetUnlessAssigned(site.getId(), equipmentId)) {
                    removed++;
                }
            }
            if (removed > 0) {
                log.info("fleet pruned: site={} removed={}", site.getId(), removed);
            }
        }
    }

    private static Long parse(String member) {
        try {
            return Long.valueOf(member);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
