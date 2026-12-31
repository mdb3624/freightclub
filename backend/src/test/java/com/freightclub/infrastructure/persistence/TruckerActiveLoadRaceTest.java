package com.freightclub.infrastructure.persistence;

import com.freightclub.domain.EquipmentType;
import com.freightclub.domain.Load;
import com.freightclub.domain.LoadStatus;
import com.freightclub.domain.PayRateType;
import com.freightclub.domain.Tenant;
import com.freightclub.domain.User;
import com.freightclub.domain.UserRole;
import com.freightclub.exception.LoadNotClaimableException;
import com.freightclub.repository.LoadRepository;
import com.freightclub.repository.TenantRepository;
import com.freightclub.repository.UserRepository;
import com.freightclub.security.TenantContextHolder;
import com.freightclub.service.LoadService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * US-889 BR-7 / AC-2b (Gate 1 Q5): one trucker, two simultaneous claims of DIFFERENT loads.
 * claimLoad checks "no active load" and then locks the LOAD row, so before the partial unique
 * index uq_loads_one_active_per_trucker both claims could pass the check. This test is
 * deliberately NOT @Transactional: it needs real concurrent transactions.
 *
 * Probabilistic RED (the race does not hit on every run, hence many rounds); deterministic
 * GREEN once the index exists: exactly one winner per round, always.
 */
@SpringBootTest
@ActiveProfiles("test")
class TruckerActiveLoadRaceTest {

    private static final int ROUNDS = 25;

    @Autowired private LoadService loadService;
    @Autowired private LoadRepository loadRepository;
    @Autowired private TenantRepository tenantRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate tx;

    @Test
    void twoSimultaneousClaimsByOneTrucker_yieldExactlyOneActiveLoad() throws Exception {
        String shipperTenant = newTenant("race-shipper");
        String shipperId = newUser(shipperTenant, UserRole.SHIPPER, "race-shipper");
        String truckerTenant = newTenant("race-trucker");
        String truckerId = newUser(truckerTenant, UserRole.TRUCKER, "race-trucker");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                String loadA = newOpenLoad(shipperTenant, shipperId);
                String loadB = newOpenLoad(shipperTenant, shipperId);

                CountDownLatch go = new CountDownLatch(1);
                Future<Boolean> a = pool.submit(claim(go, truckerTenant, truckerId, loadA));
                Future<Boolean> b = pool.submit(claim(go, truckerTenant, truckerId, loadB));
                go.countDown();
                boolean wonA = a.get();
                boolean wonB = b.get();

                assertThat(wonA && wonB)
                        .as("round %d: both claims succeeded, trucker holds two active loads", round)
                        .isFalse();
                assertThat(activeLoadsOf(truckerId))
                        .as("round %d: at most one active load per trucker", round)
                        .isLessThanOrEqualTo(1);

                // free the trucker for the next round (shipper-side reset, the only actor allowed)
                resetLoads(shipperTenant, List.of(loadA, loadB));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private Callable<Boolean> claim(CountDownLatch go, String tenantId, String userId, String loadId) {
        return () -> {
            go.await();
            TenantContextHolder.setTenantId(tenantId);
            TenantContextHolder.setUserId(userId);
            try {
                loadService.claimLoad(loadId, userId);
                return true;
            } catch (LoadNotClaimableException e) {
                return false;
            } finally {
                TenantContextHolder.clear();
            }
        };
    }

    private int activeLoadsOf(String truckerId) {
        // the runtime role cannot see another tenant's loads without context; read as the trucker
        Integer n = tx.execute(status -> {
            TenantContextHolder.setTenantId(tenantOf(truckerId));
            TenantContextHolder.setUserId(truckerId);
            try {
                return jdbc.queryForObject(
                        "SELECT count(*) FROM freightclub.loads WHERE trucker_id = ? AND status IN ('CLAIMED','IN_TRANSIT')",
                        Integer.class, truckerId);
            } finally {
                TenantContextHolder.clear();
            }
        });
        return n == null ? 0 : n;
    }

    private String tenantOf(String userId) {
        return tenantByUser.get(userId);
    }

    private final java.util.Map<String, String> tenantByUser = new java.util.concurrent.ConcurrentHashMap<>();

    private String newTenant(String label) {
        return tx.execute(status -> {
            Tenant tenant = new Tenant();
            tenant.setName("US889 " + label + " " + System.nanoTime());
            tenant.setJoinCode(("J" + System.nanoTime()).substring(0, 12));
            return tenantRepository.save(tenant).getId();
        });
    }

    private String newUser(String tenantId, UserRole role, String label) {
        String id = tx.execute(status -> {
            TenantContextHolder.setTenantId(tenantId);
            try {
                User user = new User();
                user.setTenantId(tenantId);
                user.setEmail(label + "-" + System.nanoTime() + "@example.com");
                user.setPasswordHash("hash");
                user.setRole(role);
                user.setFirstName("Test");
                user.setLastName(label);
                return userRepository.saveAndFlush(user).getId();
            } finally {
                TenantContextHolder.clear();
            }
        });
        tenantByUser.put(id, tenantId);
        return id;
    }

    private String newOpenLoad(String tenantId, String shipperId) {
        return tx.execute(status -> {
            TenantContextHolder.setTenantId(tenantId);
            try {
                Load load = new Load();
                load.setTenantId(tenantId);
                load.setShipperId(shipperId);
                load.setStatus(LoadStatus.OPEN);
                load.setOriginCity("Dallas");
                load.setOriginState("TX");
                load.setOriginZip("75001");
                load.setOriginAddress1("1 Origin St");
                load.setDestinationCity("Austin");
                load.setDestinationState("TX");
                load.setDestinationZip("73301");
                load.setDestinationAddress1("1 Dest St");
                load.setPickupFrom(LocalDateTime.now().plusDays(1));
                load.setPickupTo(LocalDateTime.now().plusDays(1).plusHours(4));
                load.setDeliveryFrom(LocalDateTime.now().plusDays(2));
                load.setDeliveryTo(LocalDateTime.now().plusDays(2).plusHours(4));
                load.setCommodity("Pallets");
                load.setWeightLbs(BigDecimal.valueOf(10000));
                load.setEquipmentType(EquipmentType.DRY_VAN);
                load.setPayRate(BigDecimal.valueOf(2000));
                load.setPayRateType(PayRateType.FLAT_RATE);
                return loadRepository.saveAndFlush(load).getId();
            } finally {
                TenantContextHolder.clear();
            }
        });
    }

    /** Shipper-side: return the round's loads to a state where the trucker holds none. */
    private void resetLoads(String shipperTenant, List<String> loadIds) {
        tx.executeWithoutResult(status -> {
            TenantContextHolder.setTenantId(shipperTenant);
            try {
                for (String id : loadIds) {
                    jdbc.update("DELETE FROM freightclub.load_events WHERE load_id = ?", id);
                    jdbc.update("DELETE FROM freightclub.claims WHERE load_id = ?", id);
                    jdbc.update("UPDATE freightclub.loads SET status = 'CANCELLED', trucker_id = NULL WHERE id = ?", id);
                }
            } finally {
                TenantContextHolder.clear();
            }
        });
    }
}
