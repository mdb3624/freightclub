package com.freightclub.infrastructure.persistence;

import com.freightclub.domain.Claim;
import com.freightclub.domain.ClaimStatus;
import com.freightclub.domain.DocumentType;
import com.freightclub.domain.EquipmentType;
import com.freightclub.domain.Load;
import com.freightclub.domain.LoadDocument;
import com.freightclub.domain.LoadEvent;
import com.freightclub.domain.LoadStatus;
import com.freightclub.domain.PayRateType;
import com.freightclub.domain.Tenant;
import com.freightclub.domain.User;
import com.freightclub.domain.UserRole;
import com.freightclub.dto.CreateRatingRequest;
import com.freightclub.exception.LoadNotClaimableException;
import com.freightclub.exception.LoadNotFoundException;
import com.freightclub.exception.RatingNotAllowedException;
import com.freightclub.modules.payment.infrastructure.InvoiceRepository;
import com.freightclub.repository.ClaimRepository;
import com.freightclub.repository.DocumentRepository;
import com.freightclub.repository.LoadEventRepository;
import com.freightclub.repository.LoadRepository;
import com.freightclub.repository.RatingRepository;
import com.freightclub.repository.TenantRepository;
import com.freightclub.repository.UserRepository;
import com.freightclub.security.TenantContextHolder;
import com.freightclub.service.DocumentService;
import com.freightclub.service.LoadService;
import com.freightclub.service.RatingService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * US-889 (RED first): trucker claim, BOL, pickup, POD and delivery against REAL row-level
 * security. Shippers and truckers are separate tenants and every load row carries the
 * shipper's tenant_id, so each step below crosses tenants. Runs as the non-superuser
 * freightclub_runtime (see TenantIsolationEnforcementTest), so policies genuinely apply.
 *
 * Traceability: AC-1, AC-2, AC-2b, AC-2c, AC-3, AC-4, AC-5; BR-1..BR-9.
 * Design: docs/architecture/US-889_Cross_Tenant_Write_RLS_Design.md
 *
 * Each test is its own rolled-back transaction. A failed statement aborts a Postgres
 * transaction, so every "must be rejected" assertion lives in its own test.
 *
 * Guard tests (AC-3, AC-4, AC-5 and the column guard) PASS before the fix and must still pass
 * after it. They are written first so an over-permissive policy turns the suite red.
 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
class TruckerLifecycleRlsTest {

    @Autowired private LoadService loadService;
    @Autowired private DocumentService documentService;
    @Autowired private LoadRepository loadRepository;
    @Autowired private LoadEventRepository loadEventRepository;
    @Autowired private ClaimRepository claimRepository;
    @Autowired private DocumentRepository documentRepository;
    @Autowired private InvoiceRepository invoiceRepository;
    @Autowired private TenantRepository tenantRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private RatingService ratingService;
    @Autowired private RatingRepository ratingRepository;
    @Autowired private JdbcTemplate jdbc;

    private Actor shipper;
    private Actor trucker;
    private Actor otherTrucker;

    @AfterEach
    void clearContext() {
        TenantContextHolder.clear();
    }

    // ---------------------------------------------------------------- AC-1

    @Test
    void ac1_truckerCanClaimOpenLoadOfAnotherTenant() {
        Load load = givenOpenLoad();

        asTrucker();
        loadService.claimLoad(load.getId(), trucker.userId);

        asShipper();
        Load reloaded = loadRepository.findByIdAndDeletedAtIsNull(load.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(LoadStatus.CLAIMED);
        assertThat(reloaded.getTruckerId()).isEqualTo(trucker.userId);
        assertThat(count("claims", load.getId())).as("claim row").isEqualTo(1);
        assertThat(loadEventRepository.findByLoadIdOrderByCreatedAtAsc(load.getId()))
                .extracting(e -> e.getEventType()).contains("CLAIMED");
    }

    // ---------------------------------------------------------------- AC-2

    @Test
    void ac2_truckerCanRunFullLifecycleToDeliveredAndInvoiceIsCreated() {
        Load load = givenOpenLoad();

        asTrucker();
        loadService.claimLoad(load.getId(), trucker.userId);
        documentService.uploadBolPhoto(load.getId(), trucker.userId, photo("bol.jpg"));
        loadService.markPickedUp(load.getId(), trucker.userId, null, null);
        documentService.uploadPodPhoto(load.getId(), trucker.userId, photo("pod.jpg"));
        loadService.markDelivered(load.getId(), trucker.userId);

        asShipper();
        Load reloaded = loadRepository.findByIdAndDeletedAtIsNull(load.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(LoadStatus.DELIVERED);
        assertThat(loadEventRepository.findByLoadIdOrderByCreatedAtAsc(load.getId()))
                .extracting(e -> e.getEventType()).contains("CLAIMED", "PICKED_UP", "DELIVERED");
        assertThat(invoiceRepository.existsByLoadId(load.getId()))
                .as("delivery must create the PENDING invoice, not silently skip it (design F3)")
                .isTrue();
    }

    // ---------------------------------------------------------------- AC-2b

    @Test
    void ac2b_truckerWithActiveLoadCannotClaimASecondOne() {
        Load first = givenOpenLoad();
        Load second = givenOpenLoad();

        asTrucker();
        loadService.claimLoad(first.getId(), trucker.userId);

        assertThatThrownBy(() -> loadService.claimLoad(second.getId(), trucker.userId))
                .isInstanceOf(LoadNotClaimableException.class)
                .hasMessageContaining("already have an active load");
    }

    // ---------------------------------------------------------------- AC-2c

    @Test
    void ac2c_truckerKeepsReadAccessToDeliveredLoadEventsAndDocuments() {
        Load load = givenOpenLoad();
        asTrucker();
        loadService.claimLoad(load.getId(), trucker.userId);
        documentService.uploadBolPhoto(load.getId(), trucker.userId, photo("bol.jpg"));
        loadService.markPickedUp(load.getId(), trucker.userId, null, null);
        documentService.uploadPodPhoto(load.getId(), trucker.userId, photo("pod.jpg"));
        loadService.markDelivered(load.getId(), trucker.userId);

        asTrucker();
        assertThat(loadRepository.findByIdAndDeletedAtIsNull(load.getId())).isPresent();
        assertThat(loadEventRepository.findByLoadIdOrderByCreatedAtAsc(load.getId())).isNotEmpty();
        assertThat(documentService.getLoadDocuments(load.getId(), trucker.userId))
                .as("BR-8/BR-9: all documents of the assigned load stay readable after delivery (generated BOL + BOL photo + POD photo)")
                .hasSize(3);
    }

    @Test
    void ac2c_truckerCannotWriteEventsAfterDelivery() {
        Load load = givenOpenLoad();
        asTrucker();
        loadService.claimLoad(load.getId(), trucker.userId);
        documentService.uploadBolPhoto(load.getId(), trucker.userId, photo("bol.jpg"));
        loadService.markPickedUp(load.getId(), trucker.userId, null, null);
        documentService.uploadPodPhoto(load.getId(), trucker.userId, photo("pod.jpg"));
        loadService.markDelivered(load.getId(), trucker.userId);

        asTrucker();
        assertThatThrownBy(() -> insertEvent(load, trucker.userId, "LATE_WRITE"))
                .as("BR-8: write access ends when the load leaves CLAIMED/IN_TRANSIT")
                .isInstanceOf(DataAccessException.class);
    }

    // ---------------------------------------------------------------- AC-3 (guard)

    @Test
    void ac3_shipperSeesItsOwnLoadEventsAndClaimAfterTruckerClaims() {
        Load load = claimedLoad();

        asShipper();
        assertThat(loadRepository.findByIdAndDeletedAtIsNull(load.getId())).isPresent();
        assertThat(loadEventRepository.findByLoadIdOrderByCreatedAtAsc(load.getId())).isNotEmpty();
        assertThat(count("claims", load.getId())).isEqualTo(1);
    }

    @Test
    void ac3_shipperStillUpdatesItsOwnLoad() {
        Load load = givenOpenLoad();

        asShipper();
        int updated = jdbc.update("UPDATE freightclub.loads SET commodity = ? WHERE id = ?",
                "Shipper edit", load.getId());

        assertThat(updated).isEqualTo(1);
    }

    // ---------------------------------------------------------------- AC-4 (guards)

    @Test
    void ac4_unassignedTruckerCannotReadAClaimedLoad() {
        Load load = claimedLoad();

        asOtherTrucker();
        assertThat(loadRepository.findByIdAndDeletedAtIsNull(load.getId())).isEmpty();
        assertThat(count("load_events", load.getId())).isZero();
        assertThat(count("claims", load.getId())).isZero();
        assertThat(count("load_documents", load.getId())).isZero();
    }

    @Test
    void ac4_unassignedTruckerCannotUpdateAClaimedLoad() {
        Load load = claimedLoad();

        asOtherTrucker();
        int updated = jdbc.update("UPDATE freightclub.loads SET status = 'IN_TRANSIT' WHERE id = ?",
                load.getId());

        assertThat(updated).as("RLS must hide the row from UPDATE").isZero();
    }

    @Test
    void ac4_unassignedTruckerCannotWriteEventsForAClaimedLoad() {
        Load load = claimedLoad();

        asOtherTrucker();
        assertThatThrownBy(() -> insertEvent(load, otherTrucker.userId, "FORGED"))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void ac4_assignedTruckerCannotForgeAnotherUsersEvent() {
        Load load = claimedLoad();

        asTrucker();
        assertThatThrownBy(() -> insertEvent(load, otherTrucker.userId, "FORGED"))
                .as("actor_id must equal the caller")
                .isInstanceOf(DataAccessException.class);
    }

    // ---------------------------------------------------------------- column guard

    @Test
    void columnGuard_truckerCannotChangePayRateOfAHeldLoad() {
        Load load = claimedLoad();

        asTrucker();
        assertThatThrownBy(() -> {
            int rows = jdbc.update("UPDATE freightclub.loads SET pay_rate = 99999 WHERE id = ?", load.getId());
            // Before the fix RLS hides the row (0 rows). After it, the trigger must raise.
            if (rows == 0) {
                throw new org.springframework.dao.EmptyResultDataAccessException("row hidden", 1);
            }
        }).isInstanceOf(DataAccessException.class);
    }

    @Test
    void columnGuard_truckerCannotMoveHeldLoadToSettled() {
        Load load = claimedLoad();

        asTrucker();
        assertThatThrownBy(() -> {
            int rows = jdbc.update("UPDATE freightclub.loads SET status = 'SETTLED' WHERE id = ?", load.getId());
            if (rows == 0) {
                throw new org.springframework.dao.EmptyResultDataAccessException("row hidden", 1);
            }
        }).isInstanceOf(DataAccessException.class);
    }

    // ---------------------------------------------------------------- AC-5

    @Test
    void ac5_noContextBound_loadsReturnZeroRows() {
        Load load = claimedLoad();

        TenantContextHolder.clear();
        assertThat(count("loads", load.getId())).isZero();
    }

    @Test
    void ac5_noContextBound_claimsReturnZeroRows() {
        Load load = claimedLoad();

        TenantContextHolder.clear();
        assertThat(count("claims", load.getId())).isZero();
    }

    @Test
    void ac5_noContextBound_eventsReturnZeroRows() {
        Load load = claimedLoad();

        TenantContextHolder.clear();
        assertThat(count("load_events", load.getId())).isZero();
    }

    @Test
    void ac5_tenantBoundButNoUser_truckerBranchesStayClosed() {
        Load load = claimedLoad();

        TenantContextHolder.clear();
        TenantContextHolder.setTenantId(trucker.tenantId);
        // no setUserId: assigned-trucker access must not apply
        assertThat(loadRepository.findByIdAndDeletedAtIsNull(load.getId())).isEmpty();
        assertThat(count("load_events", load.getId())).isZero();
    }

    // ---------------------------------------------------------------- AC-7 (ratings, design F8)

    @Test
    void ac7_truckerCanRateShipperAfterDelivery() {
        Load load = deliveredLoad();

        asTrucker();
        ratingService.rateShipper(load.getId(), trucker.userId, new CreateRatingRequest(5, "Smooth load"));

        asTrucker();
        assertThat(ratingService.getMyRatingForLoad(load.getId(), trucker.userId))
                .as("the trucker can read back the rating they wrote")
                .isPresent();
        asShipper();
        assertThat(ratingRepository.findByLoadIdAndReviewerId(load.getId(), trucker.userId))
                .as("the shipper sees the rating (it carries the shipper tenant)")
                .isPresent();
    }

    @Test
    void ac7_truckerCannotRateBeforeDelivery() {
        Load load = claimedLoad();

        asTrucker();
        assertThatThrownBy(() -> ratingService.rateShipper(load.getId(), trucker.userId, new CreateRatingRequest(4, null)))
                .isInstanceOf(RatingNotAllowedException.class);
    }

    @Test
    void ac7_unassignedTruckerCannotRateTheShipper() {
        Load load = deliveredLoad();

        asOtherTrucker();
        assertThatThrownBy(() -> ratingService.rateShipper(load.getId(), otherTrucker.userId, new CreateRatingRequest(1, null)))
                .isInstanceOf(LoadNotFoundException.class);
    }

    @Test
    void ac7_truckerCannotInsertRatingAsAnotherReviewer() {
        Load load = deliveredLoad();

        asTrucker();
        assertThatThrownBy(() -> insertRating(load, otherTrucker.userId, load.getShipperId(), "TRUCKER"))
                .as("rater_id must be the caller")
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void ac7_truckerCannotInsertRatingForALoadTheyDoNotHold() {
        Load load = deliveredLoad();

        asOtherTrucker();
        assertThatThrownBy(() -> insertRating(load, otherTrucker.userId, load.getShipperId(), "TRUCKER"))
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void ac7_truckerCannotEditOrDeleteARatingAfterWritingIt() {
        Load load = deliveredLoad();
        asTrucker();
        ratingService.rateShipper(load.getId(), trucker.userId, new CreateRatingRequest(5, null));

        asTrucker();
        int updated = jdbc.update("UPDATE freightclub.load_ratings SET rating = 1 WHERE load_id = ?", load.getId());
        int deleted = jdbc.update("DELETE FROM freightclub.load_ratings WHERE load_id = ?", load.getId());
        assertThat(updated).as("ratings are immutable for non-owners").isZero();
        assertThat(deleted).isZero();
    }

    @Test
    void ac7_unrelatedTruckerCannotReadTheRating() {
        Load load = deliveredLoad();
        asTrucker();
        ratingService.rateShipper(load.getId(), trucker.userId, new CreateRatingRequest(5, null));

        asOtherTrucker();
        Integer visible = jdbc.queryForObject(
                "SELECT count(*) FROM freightclub.load_ratings WHERE load_id = ?", Integer.class, load.getId());
        assertThat(visible).isZero();
    }

    // ---------------------------------------------------------------- helpers

    /**
     * A load already CLAIMED by {@code trucker}, written as the shipper (the one actor allowed
     * to write these rows today) so the guard tests do not depend on the claim path under test.
     */
    private Load claimedLoad() {
        Load load = givenOpenLoad();
        asShipper();
        load.setStatus(LoadStatus.CLAIMED);
        load.setTruckerId(trucker.userId);
        loadRepository.saveAndFlush(load);

        Claim claim = new Claim();
        claim.setTenantId(load.getTenantId());
        claim.setLoadId(load.getId());
        claim.setTruckerId(trucker.userId);
        claim.setStatus(ClaimStatus.ACTIVE);
        claimRepository.saveAndFlush(claim);

        LoadEvent event = new LoadEvent();
        event.setTenantId(load.getTenantId());
        event.setLoadId(load.getId());
        event.setActorId(trucker.userId);
        event.setEventType("CLAIMED");
        loadEventRepository.saveAndFlush(event);
        return load;
    }

    private Load givenOpenLoad() {
        ensureActors();
        asShipper();
        Load load = new Load();
        load.setTenantId(shipper.tenantId);
        load.setShipperId(shipper.userId);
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
        Load saved = loadRepository.saveAndFlush(load);

        // The platform-generated BOL exists from publish time; pickup locks it (design F9).
        LoadDocument bol = new LoadDocument();
        bol.setTenantId(shipper.tenantId);
        bol.setLoadId(saved.getId());
        bol.setUploadedBy(shipper.userId);
        bol.setDocumentType(DocumentType.BOL_GENERATED);
        bol.setStorageKey("test/" + saved.getId() + "/bol.pdf");
        bol.setFileUrl("test/" + saved.getId() + "/bol.pdf");
        bol.setOriginalFilename("bill-of-lading.pdf");
        bol.setContentType("application/pdf");
        bol.setFileSizeBytes(10L);
        documentRepository.saveAndFlush(bol);
        return saved;
    }

    private void ensureActors() {
        if (shipper != null) {
            return;
        }
        shipper = newActor(UserRole.SHIPPER, "shipper");
        trucker = newActor(UserRole.TRUCKER, "trucker");
        otherTrucker = newActor(UserRole.TRUCKER, "trucker2");
    }

    private Actor newActor(UserRole role, String label) {
        Tenant tenant = new Tenant();
        tenant.setName("US889 " + label + " " + System.nanoTime());
        tenant.setJoinCode(("J" + System.nanoTime()).substring(0, 12));
        Tenant savedTenant = tenantRepository.save(tenant);

        TenantContextHolder.setTenantId(savedTenant.getId());
        try {
            User user = new User();
            user.setTenantId(savedTenant.getId());
            user.setEmail(label + "-" + System.nanoTime() + "@example.com");
            user.setPasswordHash("hash");
            user.setRole(role);
            user.setFirstName("Test");
            user.setLastName(label);
            User saved = userRepository.saveAndFlush(user);
            return new Actor(savedTenant.getId(), saved.getId());
        } finally {
            TenantContextHolder.clear();
        }
    }

    private void asShipper() {
        bind(shipper);
    }

    private void asTrucker() {
        bind(trucker);
    }

    private void asOtherTrucker() {
        bind(otherTrucker);
    }

    private void bind(Actor actor) {
        loadRepository.flush();
        TenantContextHolder.clear();
        TenantContextHolder.setTenantId(actor.tenantId);
        TenantContextHolder.setUserId(actor.userId);
    }

    private int count(String table, String loadId) {
        String column = table.equals("loads") ? "id" : "load_id";
        Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM freightclub." + table + " WHERE " + column + " = ?", Integer.class, loadId);
        return n == null ? 0 : n;
    }

    private void insertEvent(Load load, String actorId, String type) {
        jdbc.update("INSERT INTO freightclub.load_events (id, tenant_id, load_id, actor_id, event_type, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, now())",
                java.util.UUID.randomUUID().toString(), load.getTenantId(), load.getId(), actorId, type);
    }

    private Load deliveredLoad() {
        Load load = givenOpenLoad();
        asTrucker();
        loadService.claimLoad(load.getId(), trucker.userId);
        documentService.uploadBolPhoto(load.getId(), trucker.userId, photo("bol.jpg"));
        loadService.markPickedUp(load.getId(), trucker.userId, null, null);
        documentService.uploadPodPhoto(load.getId(), trucker.userId, photo("pod.jpg"));
        loadService.markDelivered(load.getId(), trucker.userId);
        return load;
    }

    private void insertRating(Load load, String raterId, String rateeId, String role) {
        jdbc.update("INSERT INTO freightclub.load_ratings (id, tenant_id, load_id, rater_id, ratee_id, rating, reviewer_role) "
                        + "VALUES (?, ?, ?, ?, ?, 5, ?)",
                java.util.UUID.randomUUID().toString(), load.getTenantId(), load.getId(), raterId, rateeId, role);
    }

    private static MockMultipartFile photo(String name) {
        return new MockMultipartFile("file", name, "image/jpeg", new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x01});
    }

    private record Actor(String tenantId, String userId) {}
}
