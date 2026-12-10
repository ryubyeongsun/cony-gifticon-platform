package com.cony.payment.domain.sale.service;

import com.cony.payment.domain.sale.dto.SaleListResponseDto;
import com.cony.payment.domain.sale.dto.SaleRequestDto;
import com.cony.payment.domain.sale.dto.SaleSearchCondition;
import com.cony.payment.domain.sale.dto.SaleStatsDto;
import com.cony.payment.domain.sale.entity.Sale;
import com.cony.payment.domain.sale.enums.SaleCategory;
import com.cony.payment.domain.sale.enums.SaleSort;
import com.cony.payment.domain.sale.enums.SaleStatus;
import com.cony.payment.domain.sale.repository.SaleRepository;
import com.cony.payment.domain.sale.repository.SaleSpecification;
import com.cony.payment.domain.user.entity.User;
import com.cony.payment.domain.user.repository.UserRepository;
import com.cony.payment.domain.user.dto.UserInteractionLogRequestDto;
import com.cony.payment.domain.user.enums.EventType;
import com.cony.payment.domain.user.enums.UserStatus;
import com.cony.payment.domain.user.service.UserInteractionLogService;
import com.cony.payment.global.error.CustomException;
import com.cony.payment.global.error.ErrorCode;
import com.cony.payment.infrastructure.ai.client.AiClient;
import com.cony.payment.infrastructure.manage.client.ManageClient;
import com.cony.payment.infrastructure.manage.dto.GifticonResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.data.redis.domain.geo.Metrics;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SaleService {

    private final SaleRepository saleRepository;
    private final UserRepository userRepository;
    private final UserInteractionLogService userInteractionLogService;
    private final ManageClient manageClient;
    private final AiClient aiClient;
    private final StringRedisTemplate redisTemplate;

    private static final double SEARCH_RADIUS_KM = 5.0; // 거리순 검색 반경 (km)
    private static final String REDIS_GEO_KEY = "stores:geo";

    /**
     * 판매글 등록
     * - scheduledSaleDate가 있고 미래 날짜면 → PENDING (판매대기)
     * - scheduledSaleDate가 없거나 오늘/과거면 → ON_SALE (즉시 판매)
     */
    @Transactional
    public Long createSale(Long sellerId, SaleRequestDto request) {
        if (!userRepository.existsById(sellerId)) {
            throw new CustomException(ErrorCode.USER_NOT_FOUND);
        }

        // 이미 판매 등록된 기프티콘인지 확인 (중복 방지 - 판매완료 제외)
        if (saleRepository.existsByGifticonIdAndStatusNot(request.getGifticonId(), SaleStatus.SOLD_OUT)) {
            throw new CustomException(ErrorCode.DUPLICATE_SALE);
        }

        // 기프티콘 정보 조회 (Manage 서버 연동)
        GifticonResponse gifticon;
        try {
            gifticon = manageClient.getGifticon(request.getGifticonId());
        } catch (Exception e) {
            log.warn("Manage 서버 연동 실패 또는 기프티콘 없음: gifticonId={}", request.getGifticonId());
            throw new CustomException(ErrorCode.GIFTICON_NOT_FOUND);
        }

        // 유효기간 만료 체크
        if (gifticon.getExpiryDate() != null && gifticon.getExpiryDate().isBefore(LocalDate.now())) {
            log.warn("유효기간 만료된 기프티콘 판매 시도: gifticonId={}, expiryDate={}",
                    request.getGifticonId(), gifticon.getExpiryDate());
            throw new CustomException(ErrorCode.GIFTICON_EXPIRED);
        }

        Sale sale = Sale.builder()
                .sellerId(sellerId)
                .gifticonId(request.getGifticonId())
                .brandId(gifticon.getBrandId()) // 브랜드 ID 저장
                .expiryDate(gifticon.getExpiryDate()) // 유효기간 저장
                .originalPrice(request.getOriginalPrice())
                .salePrice(request.getSalePrice())
                .scheduledSaleDate(request.getScheduledSaleDate())
                .build();

        saleRepository.save(sale);

        // 판매 등록 시 임베딩 벡터 생성
        try {
            if (gifticon == null) {
                gifticon = manageClient.getGifticon(sale.getGifticonId());
            }
            String contentText = buildEmbeddingContent(gifticon, sale);
            aiClient.upsertEmbedding(sale.getId(), contentText, sale.getStatus().name());
        } catch (Exception e) {
            log.warn("AI 임베딩 upsert 실패: saleId={}, gifticonId={}, reason={}",
                    sale.getId(), sale.getGifticonId(), e.getMessage());
        }

        if (sale.getScheduledSaleDate() != null) {
            log.info("자동판매 대기 등록: saleId={}, sellerId={}, scheduledDate={}",
                    sale.getId(), sellerId, sale.getScheduledSaleDate());
        } else {
            log.info("즉시 판매 등록: saleId={}, sellerId={}", sale.getId(), sellerId);
            try {
                manageClient.updateGifticonStatus(sale.getGifticonId(), "ON_SALE");
            } catch (Exception e) {
                log.error("Manage 서버 기프티콘 상태 변경(ON_SALE) 실패: gifticonId={}", sale.getGifticonId(), e);
                throw new CustomException(ErrorCode.GIFTICON_UPDATE_FAILED);
            }
        }

        return sale.getId();
    }

    /**
     * 판매 목록 검색 (필터/정렬 포함)
     */
    public Page<SaleListResponseDto> searchSales(SaleSearchCondition condition, Pageable pageable) {
        // 정렬 조건 처리 (최신순, 유효기간순)
        // 거리순(DISTANCE)은 Redis가 필요하므로 별도 처리, 나머지는 DB 정렬
        if (condition.getSort() != SaleSort.DISTANCE) {
            Sort sort = Sort.by(Sort.Direction.DESC, "createdAt"); // 기본 최신순
            if (condition.getSort() == SaleSort.EXPIRY) {
                sort = Sort.by(Sort.Direction.ASC, "expiryDate"); // 유효기간 임박순
            }
            pageable = org.springframework.data.domain.PageRequest.of(
                    pageable.getPageNumber(), pageable.getPageSize(), sort);
        }

        // 검색어/카테고리/브랜드명은 Manage 응답을 받은 뒤 필터링하므로
        // 해당 조건 또는 거리순(좌표 포함)에서는 전체 후보를 조회해야 정확한 결과 페이지를 만들 수 있다.
        Specification<Sale> spec = SaleSpecification.search(condition);
        boolean needsMemoryFiltering = hasMemoryFilters(condition);
        boolean needsGlobalDistanceSort = condition.getSort() == SaleSort.DISTANCE
                && hasValidCoordinates(condition);

        List<Sale> sales;
        long dbTotalElements = 0;
        if (needsMemoryFiltering || needsGlobalDistanceSort) {
            // 유지 가능한 DB 정렬 조건을 적용한 전체 후보 조회. 필터/거리 정렬 후 메모리에서 페이지를 자른다.
            sales = saleRepository.findAll(spec, pageable.getSort());
            dbTotalElements = sales.size();
        } else {
            // 필터가 없는 일반 검색은 기존 DB 페이지네이션을 유지한다.
            Page<Sale> salePage = saleRepository.findAll(spec, pageable);
            sales = salePage.getContent();
            dbTotalElements = salePage.getTotalElements();
        }

        if (sales.isEmpty()) {
            return new PageImpl<>(Collections.emptyList(), pageable, dbTotalElements);
        }

        // --- 여기서부터는 DTO 변환 및 추가 정보 매핑 ---

        // 2. 기프티콘 ID 목록 추출
        List<Long> gifticonIds = sales.stream()
                .map(Sale::getGifticonId)
                .distinct()
                .collect(Collectors.toList());

        // 3. Manage 서버에서 기프티콘 정보 조회 (Batch)
        Map<Long, GifticonResponse> gifticonMap = fetchGifticonInfos(gifticonIds);

        // 4. Sale + Gifticon 정보로 DTO 변환
        List<SaleListResponseDto> dtoList = sales.stream()
                .map(sale -> SaleListResponseDto.of(sale, gifticonMap.get(sale.getGifticonId())))
                .collect(Collectors.toList());

        // 5. 메모리 필터링 (키워드, 카테고리, 브랜드 이름)
        // -> 브랜드ID로 검색이 아니라 '브랜드 이름' 검색인 경우 여기서 처리해야 함 (현재 구조상 한계)
        // -> DB 필터링으로 못한 부분만 여기서 수행
        dtoList = applyFilters(dtoList, condition);

        // 6. 거리순 정렬 (Redis Geo)
        // -> 유효기간/최신순은 이미 DB에서 정렬해왔으므로 패스
        if (condition.getSort() == SaleSort.DISTANCE) {
            dtoList = applyDistanceSorting(dtoList, condition);
        }

        if (needsMemoryFiltering || needsGlobalDistanceSort) {
            return pageInMemory(dtoList, pageable);
        }
        // DB 페이지네이션이 이미 적용된 경우에는 추가 필터가 없으므로 전체 DB 개수를 사용한다.
        return new PageImpl<>(dtoList, pageable, dbTotalElements);
    }

    private boolean hasMemoryFilters(SaleSearchCondition condition) {
        return (condition.getKeyword() != null && !condition.getKeyword().isBlank())
                || (condition.getBrand() != null && !condition.getBrand().isBlank())
                || (condition.getCategory() != null && condition.getCategory() != SaleCategory.ALL);
    }

    private Page<SaleListResponseDto> pageInMemory(List<SaleListResponseDto> results, Pageable pageable) {
        long total = results.size();
        long start = pageable.getOffset();
        if (start >= total) {
            return new PageImpl<>(Collections.emptyList(), pageable, total);
        }
        int fromIndex = (int) start;
        int toIndex = (int) Math.min(start + pageable.getPageSize(), total);
        return new PageImpl<>(results.subList(fromIndex, toIndex), pageable, total);
    }

    private boolean hasValidCoordinates(SaleSearchCondition condition) {
        Double latitude = condition.getLatitude();
        Double longitude = condition.getLongitude();
        return latitude != null && longitude != null
                && Double.isFinite(latitude) && Double.isFinite(longitude)
                && latitude >= -90 && latitude <= 90
                && longitude >= -180 && longitude <= 180;
    }

    /**
     * 거리순 정렬 적용
     */
    private List<SaleListResponseDto> applyDistanceSorting(List<SaleListResponseDto> list,
            SaleSearchCondition condition) {
        Map<String, Double> brandDistanceMap = Collections.emptyMap();
        if (hasValidCoordinates(condition)) {
            brandDistanceMap = getBrandMinDistances(condition.getLatitude(), condition.getLongitude());
        }

        if (brandDistanceMap.isEmpty()) {
            return list;
        }

        Map<String, Double> finalBrandDistanceMap = brandDistanceMap;
        return list.stream()
                .sorted(Comparator.comparing(
                        (SaleListResponseDto dto) -> finalBrandDistanceMap.getOrDefault(dto.getBrandName(),
                                Double.MAX_VALUE))
                        .thenComparing(SaleListResponseDto::getCreatedAt, Comparator.reverseOrder()))
                .collect(Collectors.toList());
    }

    /**
     * Manage 서버에서 기프티콘 정보 조회
     */
    private Map<Long, GifticonResponse> fetchGifticonInfos(List<Long> gifticonIds) {
        try {
            return manageClient.getGifticons(gifticonIds);
        } catch (Exception e) {
            log.warn("Manage 서버 연동 실패, 기프티콘 정보 없이 응답: {}", e.getMessage());
            return Collections.emptyMap();
        }
    }

    /**
     * 필터링 적용 (키워드, 카테고리, 브랜드)
     */
    private List<SaleListResponseDto> applyFilters(List<SaleListResponseDto> list, SaleSearchCondition condition) {
        return list.stream()
                .filter(dto -> filterByKeyword(dto, condition.getKeyword()))
                .filter(dto -> filterByCategory(dto, condition.getCategory()))
                .filter(dto -> filterByBrand(dto, condition.getBrand()))
                .collect(Collectors.toList());
    }

    private boolean filterByKeyword(SaleListResponseDto dto, String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return true;
        }
        String lowerKeyword = keyword.toLowerCase();
        boolean matchBrand = dto.getBrandName() != null && dto.getBrandName().toLowerCase().contains(lowerKeyword);
        boolean matchProduct = dto.getProductName() != null
                && dto.getProductName().toLowerCase().contains(lowerKeyword);
        return matchBrand || matchProduct;
    }

    private boolean filterByCategory(SaleListResponseDto dto, SaleCategory category) {
        if (category == null || category == SaleCategory.ALL) {
            return true;
        }
        if (dto.getCategoryName() == null) {
            return false;
        }
        // 카테고리 매칭 (대소문자 무시)
        return dto.getCategoryName().equalsIgnoreCase(category.name()) ||
                dto.getCategoryName().equalsIgnoreCase(category.getDescription());
    }

    private boolean filterByBrand(SaleListResponseDto dto, String brand) {
        if (brand == null || brand.isBlank()) {
            return true;
        }
        return dto.getBrandName() != null && dto.getBrandName().equalsIgnoreCase(brand);
    }

    /**
     * 현재 위치 기준 반경 내 브랜드별 최소 거리 조회 (Redis)
     */
    private Map<String, Double> getBrandMinDistances(double lat, double lon) {
        // 1. Redis GEO Search (반경 5km)
        Distance radius = new Distance(SEARCH_RADIUS_KM, Metrics.KILOMETERS);
        GeoResults<RedisGeoCommands.GeoLocation<String>> geoResults = redisTemplate.opsForGeo()
                .search(REDIS_GEO_KEY,
                        GeoReference.fromCoordinate(lon, lat),
                        radius,
                        RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs().includeDistance());

        if (geoResults == null || geoResults.getContent().isEmpty()) {
            return Collections.emptyMap();
        }

        List<GeoResult<RedisGeoCommands.GeoLocation<String>>> results = geoResults.getContent();

        // 2. Pipeline을 통해 각 storeId에 대한 brandName 조회
        List<Object> brandNames = redisTemplate.executePipelined((RedisCallback<Object>) connection -> {
            RedisSerializer<String> serializer = redisTemplate.getStringSerializer();
            for (GeoResult<RedisGeoCommands.GeoLocation<String>> result : results) {
                String storeId = result.getContent().getName();
                byte[] key = serializer.serialize("stores:info:" + storeId);
                byte[] field = serializer.serialize("brandName");
                connection.hashCommands().hGet(key, field);
            }
            return null;
        });

        // 3. 결과 매핑 (BrandName -> Min Distance)
        Map<String, Double> brandMinDistanceMap = new HashMap<>();
        for (int i = 0; i < results.size(); i++) {
            Object brandNameObj = brandNames.get(i);
            if (brandNameObj == null)
                continue;

            String brandName = (String) brandNameObj;
            double distance = results.get(i).getDistance().getValue(); // km 단위 (Metrics.KILOMETERS 기준이면)

            // 같은 브랜드가 여러 매장일 경우, 더 가까운 거리로 갱신
            if (brandMinDistanceMap.containsKey(brandName)) {
                double currentMin = brandMinDistanceMap.get(brandName);
                if (distance < currentMin) {
                    brandMinDistanceMap.put(brandName, distance);
                }
            } else {
                brandMinDistanceMap.put(brandName, distance);
            }
        }
        return brandMinDistanceMap;
    }

    /**
     * 판매중인 브랜드 목록 조회
     */
    public List<String> getSaleBrands() {
        Specification<Sale> spec = SaleSpecification.search(null);
        List<Sale> sales = saleRepository.findAll(spec);

        if (sales.isEmpty()) {
            return Collections.emptyList();
        }

        List<Long> gifticonIds = sales.stream()
                .map(Sale::getGifticonId)
                .distinct()
                .collect(Collectors.toList());

        Map<Long, GifticonResponse> gifticonMap = fetchGifticonInfos(gifticonIds);

        return gifticonMap.values().stream()
                .map(GifticonResponse::getBrandName)
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .collect(Collectors.toList());
    }

    /**
     * 판매글 상세 조회 (기프티콘 정보 포함)
     */
    @Transactional
    public SaleListResponseDto getSaleDetail(Long saleId) {
        Sale sale = saleRepository.findById(saleId)
                .orElseThrow(() -> new CustomException(ErrorCode.SALE_NOT_FOUND));

        // 판매자 상태 체크 (정지/밴 유저의 판매글은 조회 불가)
        User seller = userRepository.findById(sale.getSellerId()).orElse(null);
        if (seller != null && seller.getStatus() != UserStatus.ACTIVE) {
            throw new CustomException(ErrorCode.SALE_NOT_FOUND);
        }

        // 기프티콘 정보 조회
        GifticonResponse gifticon = null;
        try {
            gifticon = manageClient.getGifticon(sale.getGifticonId());
        } catch (Exception e) {
            log.warn("기프티콘 정보 조회 실패: gifticonId={}", sale.getGifticonId());
        }

        // 사용자 행동 로그 CLICK 저장
        try {
            userInteractionLogService.createInteraction(
                    new UserInteractionLogRequestDto(saleId, EventType.CLICK));
        } catch (Exception e) {
            log.warn("사용자 행동 로그 저장 실패: saleId={}, reason={}", saleId, e.getMessage());
        }

        return SaleListResponseDto.of(sale, gifticon);
    }

    /**
     * 내 판매글 목록 조회 (상태별 필터 + 검색 + 기프티콘 정보 포함)
     * - ON_SALE, PENDING 상태는 유효기간 만료되지 않은 것만 조회
     * - SOLD_OUT은 만료 여부와 관계없이 조회 (판매 완료 이력)
     */
    public Page<SaleListResponseDto> getMySalesWithGifticon(Long sellerId, SaleStatus status, String keyword,
            Pageable pageable) {
        Page<Sale> salePage;

        if (status != null) {
            // ON_SALE, PENDING은 유효기간 체크
            if (status == SaleStatus.ON_SALE || status == SaleStatus.PENDING) {
                salePage = saleRepository.findBySellerIdAndStatusAndNotExpired(
                        sellerId, status, LocalDate.now(), pageable);
            } else {
                // SOLD_OUT은 만료 여부 관계없이 조회
                salePage = saleRepository.findBySellerIdAndStatusOrderByCreatedAtDesc(sellerId, status, pageable);
            }
        } else {
            salePage = saleRepository.findBySellerIdOrderByCreatedAtDesc(sellerId, pageable);
        }

        List<Sale> sales = salePage.getContent();

        if (sales.isEmpty()) {
            return new PageImpl<>(Collections.emptyList(), pageable, 0);
        }

        // 기프티콘 ID 목록 추출
        List<Long> gifticonIds = sales.stream()
                .map(Sale::getGifticonId)
                .distinct()
                .collect(Collectors.toList());

        // Manage 서버에서 기프티콘 정보 조회
        Map<Long, GifticonResponse> gifticonMap = fetchGifticonInfos(gifticonIds);

        // Sale + Gifticon 정보로 DTO 변환
        List<SaleListResponseDto> dtoList = sales.stream()
                .map(sale -> SaleListResponseDto.of(sale, gifticonMap.get(sale.getGifticonId())))
                .collect(Collectors.toList());

        // 키워드 검색 필터링 (브랜드명, 상품명)
        if (keyword != null && !keyword.isBlank()) {
            String lowerKeyword = keyword.toLowerCase();
            dtoList = dtoList.stream()
                    .filter(dto -> {
                        boolean matchBrand = dto.getBrandName() != null
                                && dto.getBrandName().toLowerCase().contains(lowerKeyword);
                        boolean matchProduct = dto.getProductName() != null
                                && dto.getProductName().toLowerCase().contains(lowerKeyword);
                        return matchBrand || matchProduct;
                    })
                    .collect(Collectors.toList());
        }

        return new PageImpl<>(dtoList, pageable, dtoList.size());
    }

    /**
     * 판매 취소 (데이터 삭제) - 판매대기/판매중 모두 가능
     * - 비관적 락을 사용하여 구매와의 동시성 문제 방지
     */
    @Transactional
    public void cancelSale(Long userId, Long saleId) {
        Sale sale = saleRepository.findByIdWithLock(saleId)
                .orElseThrow(() -> new CustomException(ErrorCode.SALE_NOT_FOUND));

        // 본인 판매글인지 확인
        if (!sale.getSellerId().equals(userId)) {
            throw new CustomException(ErrorCode.SALE_NOT_OWNED);
        }

        // 판매대기 또는 판매중인 상품만 취소 가능
        if (sale.getStatus() == SaleStatus.SOLD_OUT) {
            throw new CustomException(ErrorCode.INVALID_SALE_STATUS);
        }

        try {
            // 판매 취소 시 임베딩에서는 벡터 값 삭제 하지 않고 CANCELED로 상태 변경
            aiClient.updateEmbeddingStatus(sale.getId(), "CANCELED");
        } catch (Exception e) {
            log.warn("AI 임베딩 상태 변경 실패(판매 취소): saleId={}, reason={}",
                    sale.getId(), e.getMessage());
        }

        Long gifticonId = sale.getGifticonId();
        saleRepository.delete(sale);

        // Manage 서버에 자동판매 설정 해제 요청
        try {
            manageClient.markAutoSaleProcessed(gifticonId);
        } catch (Exception e) {
            // Manage 서버 통신 실패하더라도 판매 취소는 진행
            log.warn("판매 취소 후 Manage 서버 자동판매 설정 해제 실패: gifticonId={}", gifticonId, e);
        }

        // Manage 서버 상태 복구 (NOT_USED)
        try {
            // 판매 취소 시 Manage 서버의 상태를 다시 '미사용(NOT_USED)'으로 되돌립니다.
            manageClient.updateGifticonStatus(gifticonId, "NOT_USED");
        } catch (Exception e) {
            log.error("판매 취소 후 Manage 서버 상태 복구(NOT_USED) 실패: gifticonId={}", gifticonId, e);
            throw new CustomException(ErrorCode.GIFTICON_UPDATE_FAILED);
        }

        log.info("판매 취소(삭제) 완료: saleId={}, userId={}, status={}", saleId, userId, sale.getStatus());
    }

    /**
     * 기프티콘 ID로 판매 취소 (내부 서버 호출용 - 기프티콘 사용 시)
     * - 권한 체크 없이 기프티콘 ID로 판매글 삭제
     * - 비관적 락을 사용하여 구매와의 동시성 문제 방지
     */
    @Transactional
    public void cancelSaleByGifticonId(Long gifticonId) {
        Sale sale = saleRepository.findByGifticonIdWithLock(gifticonId).orElse(null);

        if (sale == null) {
            log.info("판매글 없음, 취소 스킵: gifticonId={}", gifticonId);
            return;
        }

        // 이미 판매완료된 상품은 취소 불가
        if (sale.getStatus() == SaleStatus.SOLD_OUT) {
            log.info("이미 판매완료된 상품, 취소 스킵: saleId={}, gifticonId={}", sale.getId(), gifticonId);
            return;
        }

        try {
            aiClient.updateEmbeddingStatus(sale.getId(), "CANCELED");
        } catch (Exception e) {
            log.warn("AI 임베딩 상태 변경 실패(기프티콘 사용으로 인한 판매 취소): saleId={}, reason={}",
                    sale.getId(), e.getMessage());
        }

        saleRepository.delete(sale);
        log.info("기프티콘 사용으로 인한 판매 취소 완료: saleId={}, gifticonId={}", sale.getId(), gifticonId);
    }

    /**
     * 기프티콘 ID로 판매중/판매대기 여부 확인 (내부 서버 호출용)
     */
    public boolean isSaleExistsByGifticonId(Long gifticonId) {
        return saleRepository.findByGifticonId(gifticonId)
                .map(sale -> sale.getStatus() == SaleStatus.ON_SALE || sale.getStatus() == SaleStatus.PENDING)
                .orElse(false);
    }

    /**
     * 판매 시작 (대기 -> 판매중)
     */
    @Transactional
    public void startSale(Long userId, Long saleId) {
        Sale sale = saleRepository.findById(saleId)
                .orElseThrow(() -> new CustomException(ErrorCode.SALE_NOT_FOUND));

        // 본인 판매글인지 확인
        if (!sale.getSellerId().equals(userId)) {
            throw new CustomException(ErrorCode.SALE_NOT_OWNED);
        }

        // 판매대기 상태만 판매 시작 가능
        if (sale.getStatus() != SaleStatus.PENDING) {
            throw new CustomException(ErrorCode.INVALID_SALE_STATUS);
        }

        sale.startSale();
        try {
            // 판매 시작 시 임베딩 판매 상태 ON_SALE로 변경
            aiClient.updateEmbeddingStatus(sale.getId(), SaleStatus.ON_SALE.name());
        } catch (Exception e) {
            log.warn("AI 임베딩 상태 변경 실패(판매 시작): saleId={}, reason={}",
                    sale.getId(), e.getMessage());
        }

        // Manage 서버 상태 변경 (ON_SALE)
        try {
            // 판매 대기 -> 판매 시작으로 변경 시 Manage 서버에도 ON_SALE 상태를 반영합니다.
            manageClient.updateGifticonStatus(sale.getGifticonId(), "ON_SALE");
        } catch (Exception e) {
            log.error("판매 시작 후 Manage 서버 상태 변경(ON_SALE) 실패: gifticonId={}", sale.getGifticonId(), e);
            throw new CustomException(ErrorCode.GIFTICON_UPDATE_FAILED);
        }

        log.info("판매 시작 완료: saleId={}, userId={}", saleId, userId);
    }

    /**
     * 내 판매 통계 조회
     */
    public SaleStatsDto getMySaleStats(Long sellerId) {
        long pendingCount = saleRepository.countBySellerIdAndStatus(sellerId, SaleStatus.PENDING);
        long onSaleCount = saleRepository.countBySellerIdAndStatus(sellerId, SaleStatus.ON_SALE);
        long soldOutCount = saleRepository.countBySellerIdAndStatus(sellerId, SaleStatus.SOLD_OUT);

        return SaleStatsDto.builder()
                .pendingCount(pendingCount)
                .onSaleCount(onSaleCount)
                .soldOutCount(soldOutCount)
                .build();
    }

    /**
     * 판매글 수정 (가격 변경)
     */
    @Transactional
    public void updateSale(Long userId, Long saleId, Integer newSalePrice) {
        Sale sale = saleRepository.findById(saleId)
                .orElseThrow(() -> new CustomException(ErrorCode.SALE_NOT_FOUND));

        // 본인 판매글인지 확인
        if (!sale.getSellerId().equals(userId)) {
            throw new CustomException(ErrorCode.SALE_NOT_OWNED);
        }

        // 판매대기 또는 판매중인 상품만 수정 가능 (판매완료는 수정 불가)
        if (sale.getStatus() == SaleStatus.SOLD_OUT) {
            throw new CustomException(ErrorCode.INVALID_SALE_STATUS);
        }

        sale.updatePrice(newSalePrice);
        try {
            // 판매 가격 수정 시 임베딩 벡터 재생성(업데이트)
            GifticonResponse gifticon = manageClient.getGifticon(sale.getGifticonId());
            String contentText = buildEmbeddingContent(gifticon, sale);
            aiClient.upsertEmbedding(sale.getId(), contentText, sale.getStatus().name());
        } catch (Exception e) {
            log.warn("AI 임베딩 upsert 실패(가격 변경): saleId={}, gifticonId={}, reason={}",
                    sale.getId(), sale.getGifticonId(), e.getMessage());
        }
        log.info("판매글 수정 완료: saleId={}, newPrice={}", saleId, newSalePrice);
    }

    /**
     * 시스템 제안 목록 조회 (유효기간 1달 이내 기프티콘)
     * - Manage 서버에서 유효기간 1달 이내 + 자동판매 미설정 기프티콘 조회
     * - 이미 Sale이 등록된 기프티콘은 제외
     */
    public List<SaleListResponseDto> getSaleSuggestions(Long userId) {
        // Manage 서버에서 시스템 제안 대상 조회
        var suggestions = manageClient.getAutoSaleTargetsWithNotification();

        if (suggestions.isEmpty()) {
            return Collections.emptyList();
        }

        // 현재 사용자의 기프티콘만 필터링 + 이미 Sale이 등록된 건 제외
        return suggestions.stream()
                .filter(s -> s.getUserId().equals(userId))
                .filter(s -> !saleRepository.existsByGifticonIdAndStatusNot(s.getGifticonId(), SaleStatus.SOLD_OUT))
                .map(s -> {
                    Integer salePrice = s.getPlannedSalePrice() != null ? s.getPlannedSalePrice()
                            : calculateDefaultSalePrice(s.getOriginalPrice());
                    Integer discountRate = calculateDiscountRate(s.getOriginalPrice(), salePrice);

                    return SaleListResponseDto.builder()
                            .gifticonId(s.getGifticonId())
                            .sellerId(s.getUserId())
                            .originalPrice(s.getOriginalPrice())
                            .salePrice(salePrice)
                            .discountRate(discountRate)
                            .brandName(s.getBrandName())
                            .productName(s.getProductName())
                            .imageUrl(s.getImageUrl())
                            .expiryDate(s.getExpiryDate())
                            .dDay(s.getExpiryDate() != null ? (int) java.time.temporal.ChronoUnit.DAYS.between(
                                    java.time.LocalDate.now(), s.getExpiryDate()) : 0)
                            .build();
                })
                .collect(Collectors.toList());
    }

    /**
     * 기본 판매가격 계산 (20% 할인)
     */
    private Integer calculateDefaultSalePrice(Integer originalPrice) {
        if (originalPrice == null || originalPrice <= 0) {
            return 0;
        }
        int defaultDiscountRate = 20;
        return originalPrice * (100 - defaultDiscountRate) / 100;
    }

    /**
     * 시스템 제안 승인 (유효기간 임박 기프티콘 판매 등록)
     * - 사용자가 제안을 승인하면 즉시 판매 등록
     *
     * @param userId     사용자 ID
     * @param gifticonId 기프티콘 ID
     * @param salePrice  판매가격 (null이면 기본 20% 할인 적용)
     * @return 등록된 Sale ID
     */
    @Transactional
    public Long approveSuggestion(Long userId, Long gifticonId, Integer salePrice) {
        // 이미 판매 등록된 기프티콘인지 확인 (판매완료 제외)
        if (saleRepository.existsByGifticonIdAndStatusNot(gifticonId, SaleStatus.SOLD_OUT)) {
            throw new CustomException(ErrorCode.DUPLICATE_SALE);
        }

        // 기프티콘 정보 조회
        GifticonResponse gifticon = manageClient.getGifticon(gifticonId);
        if (gifticon == null) {
            throw new CustomException(ErrorCode.GIFTICON_NOT_FOUND);
        }

        // 판매가격 계산 (파라미터로 받지 않으면 기본 20% 할인)
        int finalSalePrice = salePrice != null ? salePrice : calculateDefaultSalePrice(gifticon.getOriginalPrice());

        // Sale 등록 (ON_SALE - 즉시 판매)
        Sale sale = Sale.builder()
                .sellerId(userId)
                .gifticonId(gifticonId)
                .brandId(gifticon.getBrandId())
                .expiryDate(gifticon.getExpiryDate())
                .originalPrice(gifticon.getOriginalPrice())
                .salePrice(finalSalePrice)
                .build();

        saleRepository.save(sale);

        // Manage 서버 상태 변경 (ON_SALE)
        try {
            manageClient.updateGifticonStatus(gifticonId, "ON_SALE");
        } catch (Exception e) {
            log.error("제안 승인 후 Manage 서버 상태 변경(ON_SALE) 실패: gifticonId={}", gifticonId, e);
            throw new CustomException(ErrorCode.GIFTICON_UPDATE_FAILED);
        }

        log.info("제안 승인 판매 등록: saleId={}, userId={}, gifticonId={}, salePrice={}",
                sale.getId(), userId, gifticonId, finalSalePrice);

        return sale.getId();
    }

    /**
     * 할인율 계산
     */
    private Integer calculateDiscountRate(Integer originalPrice, Integer salePrice) {
        if (originalPrice == null || originalPrice <= 0) {
            return 0;
        }
        return (int) Math.round((1 - (double) salePrice / originalPrice) * 100);
    }

    /**
     * 임베딩 텍스트 정규화
     */
    private String buildEmbeddingContent(GifticonResponse gifticon, Sale sale) {
        String category = safeText(gifticon != null ? gifticon.getCategoryName() : null);
        String brand = safeText(gifticon != null ? gifticon.getBrandName() : null);
        String product = safeText(gifticon != null ? gifticon.getProductName() : null);
        String expiry = gifticon != null && gifticon.getExpiryDate() != null ? gifticon.getExpiryDate().toString() : "";
        Integer discountRate = sale.getDiscountRate() != null ? sale.getDiscountRate() : 0;

        return String.format("[%s] %s %s (부가 정보: %d%% 할인, 유효기간 %s)",
                category, brand, product, discountRate, expiry);
    }

    private String safeText(String value) {
        return value != null ? value : "";
    }
}
