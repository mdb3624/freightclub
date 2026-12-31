package com.freightclub.service;

import com.freightclub.domain.Claim;
import com.freightclub.domain.ClaimStatus;
import com.freightclub.domain.EquipmentType;
import com.freightclub.domain.Load;
import com.freightclub.domain.LoadEvent;
import com.freightclub.domain.LoadStatus;
import com.freightclub.domain.User;
import com.freightclub.dto.CreateLoadRequest;
import com.freightclub.dto.LoadBoardFilter;
import com.freightclub.dto.LoadEventResponse;
import com.freightclub.dto.LoadFields;
import com.freightclub.dto.LoadResponse;
import com.freightclub.dto.LoadSummaryResponse;
import com.freightclub.dto.UpdateLoadRequest;
import com.freightclub.modules.carrier.application.CarrierCostProfileService;
import com.freightclub.modules.payment.application.PaymentService;
import com.freightclub.modules.shipper.application.ShipperProfileService;
import com.freightclub.repository.ClaimRepository;
import com.freightclub.repository.LoadEventRepository;
import com.freightclub.repository.LoadSpecifications;
import com.freightclub.exception.LoadEditForbiddenException;
import com.freightclub.exception.LoadNotClaimableException;
import com.freightclub.exception.LoadNotFoundException;
import com.freightclub.exception.LoadStatusTransitionException;
import com.freightclub.exception.DocumentUploadRequiredException;
import com.freightclub.exception.ProfileIncompleteException;
import com.freightclub.repository.LoadRepository;
import com.freightclub.repository.UserRepository;
import com.freightclub.security.TenantContextHolder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@Transactional
public class LoadService {

    private static final BigDecimal MAX_LEGAL_WEIGHT = BigDecimal.valueOf(80_000);

    private final LoadRepository loadRepository;
    private final UserRepository userRepository;
    private final DocumentService documentService;
    private final RatingService ratingService;
    private final ClaimRepository claimRepository;
    private final LoadEventRepository loadEventRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final CarrierCostProfileService carrierCostProfileService;
    private final ShipperProfileService shipperProfileService;
    private final PaymentService paymentService;
    private final BolAttestationService bolAttestationService;

    public LoadService(LoadRepository loadRepository, UserRepository userRepository,
                       DocumentService documentService, RatingService ratingService,
                       ClaimRepository claimRepository, LoadEventRepository loadEventRepository,
                       ApplicationEventPublisher eventPublisher,
                       CarrierCostProfileService carrierCostProfileService,
                       ShipperProfileService shipperProfileService,
                       PaymentService paymentService,
                       BolAttestationService bolAttestationService) {
        this.loadRepository = loadRepository;
        this.userRepository = userRepository;
        this.documentService = documentService;
        this.ratingService = ratingService;
        this.claimRepository = claimRepository;
        this.loadEventRepository = loadEventRepository;
        this.eventPublisher = eventPublisher;
        this.carrierCostProfileService = carrierCostProfileService;
        this.shipperProfileService = shipperProfileService;
        this.paymentService = paymentService;
        this.bolAttestationService = bolAttestationService;
    }

    public LoadResponse createDraft(CreateLoadRequest request, String shipperId) {
        validateWeight(request.weightLbs(), request.overweightAcknowledged());
        validateDateWindows(request.pickupFrom(), request.pickupTo(), request.deliveryFrom(), request.deliveryTo());
        Load load = new Load();
        load.setTenantId(TenantContextHolder.getTenantId());
        load.setShipperId(shipperId);
        load.setStatus(LoadStatus.DRAFT);
        applyFields(load, request);
        Load saved = loadRepository.save(load);
        writeEvent(saved, "CREATED", shipperId);
        return buildResponse(saved);
    }

    public LoadResponse createLoad(CreateLoadRequest request, String shipperId) {
        validateWeight(request.weightLbs(), request.overweightAcknowledged());
        validateDateWindows(request.pickupFrom(), request.pickupTo(), request.deliveryFrom(), request.deliveryTo());
        Load load = new Load();
        load.setTenantId(TenantContextHolder.getTenantId());
        load.setShipperId(shipperId);
        load.setStatus(LoadStatus.OPEN);
        applyFields(load, request);
        Load saved = loadRepository.save(load);
        writeEvent(saved, "CREATED", shipperId);
        documentService.generateBolOnPublish(saved);
        return buildResponse(saved);
    }

    @Transactional(readOnly = true)
    public Map<String, Long> getLoadStatusCounts(String shipperId) {
        return loadRepository.countByStatusForShipper(shipperId).stream()
                .collect(Collectors.toMap(
                        row -> row[0].toString(),
                        row -> (Long) row[1]));
    }

    @Transactional(readOnly = true)
    public Page<LoadSummaryResponse> listLoads(String shipperId, int page, int size) {
        PageRequest pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        return loadRepository
                .findByTenantIdAndShipperIdAndDeletedAtIsNull(TenantContextHolder.getTenantId(), shipperId, pageable)
                .map(LoadSummaryResponse::from);
    }

    @Transactional(readOnly = true)
    public LoadResponse getLoad(String id, String shipperId) {
        Load load = findOwnedLoad(id, shipperId);
        return buildResponse(load);
    }

    public LoadResponse updateLoad(String id, UpdateLoadRequest request, String shipperId) {
        validateWeight(request.weightLbs(), request.overweightAcknowledged());
        Load load = findOwnedLoad(id, shipperId);
        requireEditable(load);
        applyFields(load, request);
        return LoadResponse.from(loadRepository.save(load));
    }

    public LoadResponse cancelLoad(String id, String shipperId, String reason) {
        Load load = findOwnedLoad(id, shipperId);
        if (load.getStatus() == LoadStatus.DELIVERED
                || load.getStatus() == LoadStatus.SETTLED
                || load.getStatus() == LoadStatus.CANCELLED) {
            throw new LoadEditForbiddenException("Load cannot be cancelled in status: " + load.getStatus());
        }
        String previousTruckerId = load.getTruckerId();
        load.setStatus(LoadStatus.CANCELLED);
        load.setCancelReason(reason);
        Load saved = loadRepository.save(load);
        if (previousTruckerId != null) {
            cancelActiveClaim(saved.getId());
            eventPublisher.publishEvent(new LoadCancelledEvent(saved, previousTruckerId, reason));
        }
        writeEvent(saved, "CANCELLED", shipperId);
        return buildResponse(saved);
    }

    public LoadResponse publishLoad(String id, String shipperId) {
        Load load = findOwnedLoad(id, shipperId);
        if (load.getStatus() != LoadStatus.DRAFT) {
            throw new LoadEditForbiddenException("Only DRAFT loads can be published");
        }
        // [US-713] Gate: Check shipper profile completeness before publishing
        if (!shipperProfileService.isPublishReady()) {
            int completeness = shipperProfileService.getCompletenessPercent();
            throw new ProfileIncompleteException("Complete your company profile before publishing loads (" + completeness + "% complete)");
        }
        load.setStatus(LoadStatus.OPEN);
        Load saved = loadRepository.save(load);
        documentService.generateBolOnPublish(saved);
        writeEvent(saved, "PUBLISHED", shipperId);
        return LoadResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public Page<LoadSummaryResponse> listOpenLoads(String truckerId, LoadBoardFilter filter, int page, int size) {
        Sort sort = resolveSort(filter.sortBy(), filter.sortDir());
        PageRequest pageable = PageRequest.of(page, size, sort);

        // If no explicit equipment filter, default to trucker's equipment type
        LoadBoardFilter effective = filter;
        if (filter.equipmentType() == null) {
            EquipmentType truckerEquipment = userRepository.findById(truckerId)
                    .map(com.freightclub.domain.User::getEquipmentType)
                    .orElse(null);
            if (truckerEquipment != null) {
                effective = new LoadBoardFilter(
                        filter.originState(), filter.destinationState(), truckerEquipment, filter.pickupDate(),
                        filter.deliveryDate(), filter.sortBy(), filter.sortDir());
            }
        }

        org.springframework.data.domain.Page<com.freightclub.domain.Load> loadPage =
                loadRepository.findAll(LoadSpecifications.withFilter(effective), pageable);

        // [US-705] Filter loads by trucker's minimum RPM requirement.
        // [US-854] The threshold is now resolved PER LOAD using that load's
        // origin diesel region, not a single value computed once for the
        // whole page -- different loads on the same page can have different
        // origins. The profile itself is still fetched once (cached).
        com.freightclub.modules.carrier.domain.CarrierCostProfile costProfile =
                carrierCostProfileService.getCostProfile(truckerId);
        java.util.List<com.freightclub.domain.Load> filteredLoads = new java.util.ArrayList<>();
        java.util.Map<String, com.freightclub.modules.carrier.application.DieselPriceResolution> resolutionByLoadId =
                new java.util.HashMap<>();
        for (com.freightclub.domain.Load load : loadPage.getContent()) {
            BigDecimal minRpm = BigDecimal.ZERO;
            com.freightclub.modules.carrier.application.DieselPriceResolution resolution = null;
            if (costProfile != null) {
                if (costProfile.hasWizardFields()) {
                    resolution = carrierCostProfileService.resolveDieselPriceForLoad(costProfile, load.getOriginState());
                    minRpm = costProfile.calculateMinimumRPM(resolution.pricePerGallon());
                } else {
                    minRpm = costProfile.calculateMinimumRPM();
                }
            }
            if (load.getPayRate() != null && load.getPayRate().compareTo(minRpm) >= 0) {
                filteredLoads.add(load);
                resolutionByLoadId.put(load.getId(), resolution);
            }
        }

        Set<String> shipperIds = filteredLoads.stream()
                .map(com.freightclub.domain.Load::getShipperId)
                .collect(Collectors.toSet());
        Map<String, double[]> ratings = ratingService.getShipperRatingSummaries(shipperIds);

        return new org.springframework.data.domain.PageImpl<>(
                filteredLoads.stream()
                        .map(load -> {
                            double[] r = ratings.get(load.getShipperId());
                            return LoadSummaryResponse.from(
                                    load, r != null ? r[0] : null, r != null ? (long) r[1] : 0L,
                                    resolutionByLoadId.get(load.getId()));
                        })
                        .collect(Collectors.toList()),
                pageable,
                loadPage.getTotalElements()
        );
    }

    @Transactional(readOnly = true)
    public LoadResponse getOpenLoad(String id) {
        Load load = loadRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new LoadNotFoundException(id));
        return buildResponse(load);
    }

    public LoadResponse claimLoad(String id, String truckerId) {
        boolean hasActiveLoad = loadRepository.findFirstByTruckerIdAndStatusInAndDeletedAtIsNull(
                truckerId, List.of(LoadStatus.CLAIMED, LoadStatus.IN_TRANSIT)).isPresent();
        if (hasActiveLoad) {
            throw new LoadNotClaimableException("You already have an active load. Deliver it before claiming another.");
        }
        Load load = loadRepository.findByIdAndDeletedAtIsNullForUpdate(id)
                .orElseThrow(() -> new LoadNotFoundException(id));
        if (load.getStatus() != LoadStatus.OPEN) {
            throw new LoadNotClaimableException("Load is not available to claim");
        }
        load.setStatus(LoadStatus.CLAIMED);
        load.setTruckerId(truckerId);
        // US-889: flush the assignment before the claim/event rows. Hibernate runs INSERTs ahead
        // of UPDATEs, and the child-table policies only admit a trucker once the load row
        // already names them.
        Load saved = saveAssignment(load);
        recordClaim(saved, truckerId);
        writeEvent(saved, "CLAIMED", truckerId);
        eventPublisher.publishEvent(new LoadClaimedEvent(saved, truckerId));
        return buildResponse(saved);
    }

    // BR-7: the unique index uq_loads_one_active_per_trucker is the authority when two claims
    // by one trucker race past the up-front check above.
    private Load saveAssignment(Load load) {
        try {
            return loadRepository.saveAndFlush(load);
        } catch (DataIntegrityViolationException e) {
            if (String.valueOf(e.getMostSpecificCause().getMessage()).contains("uq_loads_one_active_per_trucker")) {
                throw new LoadNotClaimableException("You already have an active load. Deliver it before claiming another.");
            }
            throw e;
        }
    }

    public LoadResponse markPickedUp(String id, String truckerId, String exceptionNotes, MultipartFile exceptionPhoto) {
        Load load = findAssignedLoad(id, truckerId);
        if (load.getStatus() != LoadStatus.CLAIMED) {
            throw new LoadStatusTransitionException("Load must be CLAIMED to mark as picked up");
        }
        if (!documentService.hasBolPhoto(id)) {
            throw new DocumentUploadRequiredException(
                    "A BOL photo is required before marking the load as picked up. Upload a photo of the Bill of Lading first.");
        }
        bolAttestationService.recordAttestation(id, load.getTenantId(), truckerId, exceptionNotes, exceptionPhoto);
        load.setStatus(LoadStatus.IN_TRANSIT);
        load.setPickedUpAt(LocalDateTime.now());
        Load saved = loadRepository.save(load);
        writeEvent(saved, "PICKED_UP", truckerId);
        eventPublisher.publishEvent(new LoadPickedUpEvent(saved));
        return buildResponse(saved);
    }

    public LoadResponse markDelivered(String id, String truckerId) {
        Load load = findAssignedLoad(id, truckerId);
        if (load.getStatus() != LoadStatus.IN_TRANSIT) {
            throw new LoadStatusTransitionException("Load must be IN_TRANSIT to mark as delivered");
        }
        if (!documentService.hasPodPhoto(id)) {
            throw new DocumentUploadRequiredException(
                    "A POD photo is required before marking the load as delivered. Upload a photo of the Proof of Delivery first.");
        }
        load.setStatus(LoadStatus.DELIVERED);
        load.setDeliveredAt(LocalDateTime.now());
        Load saved = loadRepository.save(load);
        writeEvent(saved, "DELIVERED", truckerId);
        // US-889: the event must be written while the load is still IN_TRANSIT, and the invoice
        // only once the row is DELIVERED. One flush orders both (INSERTs, then the UPDATE).
        loadRepository.flush();
        eventPublisher.publishEvent(new LoadDeliveredEvent(saved, truckerId));

        // Auto-create a PENDING invoice for payment collection
        if (saved.getPayRate() != null && saved.getTruckerId() != null && saved.getShipperId() != null) {
            long loadAmountCents = saved.getPayRate()
                    .multiply(java.math.BigDecimal.valueOf(100))
                    .longValue();
            try {
                paymentService.createInvoice(
                        saved.getTenantId(),
                        saved.getId(),
                        saved.getTruckerId(),
                        saved.getShipperId(),
                        loadAmountCents);
            } catch (Exception e) {
                // Log but do not fail delivery — invoice can be created retroactively
                org.slf4j.LoggerFactory.getLogger(LoadService.class)
                        .error("Failed to auto-create invoice for load {}: {}", saved.getId(), e.getMessage(), e);
            }
        }

        return buildResponse(saved);
    }

    public LoadResponse settleLoad(String id, String shipperId) {
        Load load = loadRepository.findByIdAndTenantIdAndDeletedAtIsNull(id, TenantContextHolder.getTenantId())
                .orElseThrow(() -> new LoadNotFoundException(id));
        if (load.getStatus() != LoadStatus.DELIVERED) {
            throw new LoadStatusTransitionException("Load must be DELIVERED to settle");
        }
        load.setStatus(LoadStatus.SETTLED);
        load.setSettledAt(LocalDateTime.now());
        Load saved = loadRepository.save(load);
        writeEvent(saved, "SETTLED", shipperId);
        eventPublisher.publishEvent(new LoadSettledEvent(saved, shipperId));
        return buildResponse(saved);
    }

    public LoadResponse disputeLoad(String id, String shipperId, String reason) {
        Load load = loadRepository.findByIdAndTenantIdAndDeletedAtIsNull(id, TenantContextHolder.getTenantId())
                .orElseThrow(() -> new LoadNotFoundException(id));
        if (load.getStatus() != LoadStatus.DELIVERED) {
            throw new LoadStatusTransitionException("Load must be DELIVERED to dispute");
        }
        load.setStatus(LoadStatus.DISPUTED);
        load.setDisputedAt(LocalDateTime.now());
        load.setDisputeReason(reason);
        Load saved = loadRepository.save(load);
        writeEvent(saved, "DISPUTED", shipperId);
        eventPublisher.publishEvent(new LoadDisputedEvent(saved, shipperId));
        return buildResponse(saved);
    }

    @Transactional(readOnly = true)
    public Page<LoadSummaryResponse> getMyLoadHistory(String truckerId, int page, int size) {
        PageRequest pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "updatedAt"));
        return loadRepository
                .findByTruckerIdAndStatusInAndDeletedAtIsNull(
                        truckerId,
                        List.of(LoadStatus.DELIVERED, LoadStatus.SETTLED, LoadStatus.CANCELLED),
                        pageable)
                .map(LoadSummaryResponse::from);
    }

    @Transactional(readOnly = true)
    public Map<String, List<String>> getAvailableStates(String truckerId) {
        EquipmentType equipment = userRepository.findById(truckerId)
                .map(User::getEquipmentType)
                .orElse(null);
        if (equipment == null) {
            return Map.of("originStates", List.of(), "destinationStates", List.of());
        }
        return Map.of(
                "originStates", loadRepository.findDistinctOriginStatesByEquipmentType(equipment),
                "destinationStates", loadRepository.findDistinctDestinationStatesByEquipmentType(equipment)
        );
    }

    @Transactional(readOnly = true)
    public List<LoadEventResponse> getLoadEvents(String loadId, String requesterId) {
        // Verify the load exists and requester has access (shipper or assigned trucker)
        Load load = loadRepository.findByIdAndDeletedAtIsNull(loadId)
                .orElseThrow(() -> new LoadNotFoundException(loadId));
        boolean isShipper = load.getShipperId().equals(requesterId);
        boolean isTrucker = requesterId.equals(load.getTruckerId());
        if (!isShipper && !isTrucker) {
            throw new LoadNotFoundException(loadId); // 404 to prevent enumeration
        }
        return loadEventRepository.findByLoadIdOrderByCreatedAtAsc(loadId)
                .stream().map(LoadEventResponse::from).toList();
    }

    @Transactional(readOnly = true)
    public Optional<LoadResponse> getMyActiveLoad(String truckerId) {
        return loadRepository.findFirstByTruckerIdAndStatusInAndDeletedAtIsNull(
                        truckerId,
                        List.of(LoadStatus.CLAIMED, LoadStatus.IN_TRANSIT))
                .map(this::buildResponse);
    }

    // --- helpers ---

    /**
     * SEC-001-AC-003: Authorization check for @PreAuthorize annotation.
     * Verify load ownership (tenant_id match) for DELETE/PUT endpoints.
     * Returns false if load not found or tenant mismatch (no exception).
     */
    @Transactional(readOnly = true)
    public boolean isOwner(String loadId) {
        Optional<Load> load = loadRepository.findByIdAndTenantIdAndDeletedAtIsNull(
                loadId,
                TenantContextHolder.getTenantId()
        );
        return load.isPresent();
    }

    private Load findAssignedLoad(String id, String truckerId) {
        Load load = loadRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new LoadNotFoundException(id));
        if (!truckerId.equals(load.getTruckerId())) {
            throw new LoadNotFoundException(id); // 404 to prevent enumeration
        }
        return load;
    }

    private Load findOwnedLoad(String id, String shipperId) {
        Load load = loadRepository.findByIdAndTenantIdAndDeletedAtIsNull(id, TenantContextHolder.getTenantId())
                .orElseThrow(() -> new LoadNotFoundException(id));
        if (!load.getShipperId().equals(shipperId)) {
            throw new LoadNotFoundException(id); // 404 to prevent enumeration
        }
        return load;
    }

    private void requireEditable(Load load) {
        if (load.getStatus() != LoadStatus.DRAFT && load.getStatus() != LoadStatus.OPEN) {
            throw new LoadEditForbiddenException("Load cannot be edited in status: " + load.getStatus());
        }
    }

    private LoadResponse buildResponse(Load load) {
        User shipper = userRepository.findById(load.getShipperId()).orElse(null);
        User trucker = load.getTruckerId() != null
                ? userRepository.findById(load.getTruckerId()).orElse(null)
                : null;
        return LoadResponse.from(load, shipper, trucker);
    }

    private void applyFields(Load load, LoadFields fields) {
        load.setOriginCity(fields.originCity());
        load.setOriginState(fields.originState());
        load.setOriginZip(fields.originZip());
        load.setOriginAddress1(fields.originAddress1());
        load.setOriginAddress2(fields.originAddress2());
        load.setDestinationCity(fields.destinationCity());
        load.setDestinationState(fields.destinationState());
        load.setDestinationZip(fields.destinationZip());
        load.setDestinationAddress1(fields.destinationAddress1());
        load.setDestinationAddress2(fields.destinationAddress2());
        load.setDistanceMiles(fields.distanceMiles());
        load.setPickupFrom(fields.pickupFrom());
        load.setPickupTo(fields.pickupTo());
        load.setDeliveryFrom(fields.deliveryFrom());
        load.setDeliveryTo(fields.deliveryTo());
        load.setCommodity(fields.commodity());
        load.setWeightLbs(fields.weightLbs());
        load.setLengthFt(fields.lengthFt());
        load.setWidthFt(fields.widthFt());
        load.setHeightFt(fields.heightFt());
        load.setEquipmentType(fields.equipmentType());
        load.setPayRate(fields.payRate());
        load.setPayRateType(fields.payRateType());
        load.setPaymentTerms(fields.paymentTerms());
        load.setSpecialRequirements(fields.specialRequirements());
    }

    private void validateWeight(BigDecimal weightLbs, Boolean overweightAcknowledged) {
        if (weightLbs != null && weightLbs.compareTo(MAX_LEGAL_WEIGHT) > 0
                && !Boolean.TRUE.equals(overweightAcknowledged)) {
            throw new IllegalArgumentException(
                    "Weight exceeds the 80,000 lb federal limit. Confirm the load has a valid overweight permit.");
        }
    }

    private void validateDateWindows(java.time.LocalDateTime pickupFrom, java.time.LocalDateTime pickupTo,
                                     java.time.LocalDateTime deliveryFrom, java.time.LocalDateTime deliveryTo) {
        if (pickupFrom != null && pickupTo != null && pickupTo.isBefore(pickupFrom)) {
            throw new IllegalArgumentException("Latest Pickup cannot be before Earliest Pickup");
        }
        if (pickupTo != null && deliveryFrom != null && deliveryFrom.isBefore(pickupTo)) {
            throw new IllegalArgumentException("Earliest Delivery cannot be before Latest Pickup");
        }
        if (deliveryFrom != null && deliveryTo != null && deliveryTo.isBefore(deliveryFrom)) {
            throw new IllegalArgumentException("Latest Delivery cannot be before Earliest Delivery");
        }
    }

    private void writeEvent(Load load, String eventType, String actorId) {
        LoadEvent event = new LoadEvent();
        event.setTenantId(load.getTenantId());
        event.setLoadId(load.getId());
        event.setActorId(actorId);
        event.setEventType(eventType);
        loadEventRepository.save(event);
    }

    private void recordClaim(Load load, String truckerId) {
        Claim claim = new Claim();
        claim.setTenantId(load.getTenantId());
        claim.setLoadId(load.getId());
        claim.setTruckerId(truckerId);
        claim.setStatus(ClaimStatus.ACTIVE);
        claimRepository.save(claim);
    }

    private void cancelActiveClaim(String loadId) {
        claimRepository.findFirstByLoadIdAndStatus(loadId, ClaimStatus.ACTIVE)
                .ifPresent(claim -> {
                    claim.setStatus(ClaimStatus.CANCELLED);
                    claim.setReleasedAt(LocalDateTime.now());
                    claimRepository.save(claim);
                });
    }

    private Sort resolveSort(String sortBy, String sortDir) {
        Sort.Direction dir = "asc".equalsIgnoreCase(sortDir) ? Sort.Direction.ASC : Sort.Direction.DESC;
        if ("distance".equals(sortBy)) {
            return Sort.by(dir, "distanceMiles").and(Sort.by(Sort.Direction.ASC, "pickupFrom"));
        }
        if ("pickupDate".equals(sortBy)) {
            return Sort.by(dir, "pickupFrom");
        }
        // Default: pickup date ascending (soonest first)
        return Sort.by(Sort.Direction.ASC, "pickupFrom");
    }
}
