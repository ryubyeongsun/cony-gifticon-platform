package com.cony.payment.domain.sale.service;

import com.cony.payment.domain.sale.dto.SaleRequestDto;
import com.cony.payment.domain.sale.dto.SaleSearchCondition;
import com.cony.payment.domain.sale.entity.Sale;
import com.cony.payment.domain.sale.enums.SaleCategory;
import com.cony.payment.domain.sale.enums.SaleSort;
import com.cony.payment.domain.sale.enums.SaleStatus;
import com.cony.payment.domain.sale.repository.SaleRepository;
import com.cony.payment.domain.user.repository.UserRepository;
import com.cony.payment.infrastructure.ai.client.AiClient;
import com.cony.payment.infrastructure.manage.client.ManageClient;
import com.cony.payment.infrastructure.manage.dto.GifticonResponse;
import com.cony.payment.domain.user.service.UserInteractionLogService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import com.cony.payment.domain.sale.dto.SaleListResponseDto;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.lang.reflect.Field;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class SaleServiceTest {

    @InjectMocks
    private SaleService saleService;

    @Mock
    private SaleRepository saleRepository;
    @Mock
    private UserRepository userRepository;
    @Mock
    private ManageClient manageClient;
    @Mock
    private AiClient aiClient;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private UserInteractionLogService userInteractionLogService;

    @Test
    @DisplayName("판매 등록(즉시 판매) 성공 - Manage 서버 상태 ON_SALE 변경 호출 검증")
    void createSale_immediate_success() {
        // given
        Long sellerId = 1L;
        SaleRequestDto request = new SaleRequestDto(
                100L, 10000, 9000, null // scheduledSaleDate = null (즉시 판매)
        );

        given(userRepository.existsById(sellerId)).willReturn(true);
        given(saleRepository.existsByGifticonIdAndStatusNot(request.getGifticonId(), SaleStatus.SOLD_OUT)).willReturn(false);

        GifticonResponse gifticonResponse = GifticonResponse.builder()
                .brandId(1)
                .expiryDate(LocalDate.now().plusDays(10))
                .build();
        given(manageClient.getGifticon(request.getGifticonId())).willReturn(gifticonResponse);

        // when
        saleService.createSale(sellerId, request);

        // then
        // verify manageClient.updateGifticonStatus is called with "ON_SALE"
        verify(manageClient).updateGifticonStatus(request.getGifticonId(), "ON_SALE");
        verify(saleRepository).save(any(Sale.class));
    }

    @Test
    @DisplayName("판매 취소 성공 - Manage 서버 상태 NOT_USED 복구 호출 검증")
    void cancelSale_success() {
        // given
        Long userId = 1L;
        Long saleId = 10L;
        Long gifticonId = 100L;

        Sale sale = Sale.builder()
                .sellerId(userId)
                .gifticonId(gifticonId)
                .build();
        // Builder로 생성 시 ID가 설정되지 않을 수 있으므로 Reflection 등으로 설정하거나
        // Repository Mock이 반환하는 객체를 사용.
        // 여기서는 Repository가 반환하는 객체라고 가정.

        given(saleRepository.findByIdWithLock(saleId)).willReturn(Optional.of(sale));
        // sale.getStatus() default might be null or PENDING/ON_SALE depending on impl?
        // Let's ensure logic allows cancelling. The service checks if SOLD_OUT.
        // Assuming default status is not SOLD_OUT.

        // when
        saleService.cancelSale(userId, saleId);

        // then
        verify(manageClient).updateGifticonStatus(gifticonId, "NOT_USED");
        verify(saleRepository).delete(sale);
    }

    @Test
    @DisplayName("검색어 필터는 전체 후보에 적용하고 최종 개수 기준으로 페이지네이션한다")
    void searchSales_filtersAllCandidatesBeforePaging() {
        List<Sale> candidates = new ArrayList<>();
        Map<Long, GifticonResponse> gifticons = new HashMap<>();
        for (long id = 1; id <= 100; id++) {
            candidates.add(Sale.builder().sellerId(1L).gifticonId(id).originalPrice(100).salePrice(80).build());
            gifticons.put(id, GifticonResponse.builder().gifticonId(id).brandName("Brand")
                    .productName(id <= 35 ? "match product" : "other product").build());
        }
        given(saleRepository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(Sort.class)))
                .willReturn(candidates);
        given(manageClient.getGifticons(any())).willReturn(gifticons);

        Page<SaleListResponseDto> page = saleService.searchSales(
                SaleSearchCondition.builder().keyword("match").sort(SaleSort.LATEST).build(),
                PageRequest.of(3, 10));

        org.junit.jupiter.api.Assertions.assertEquals(35, page.getTotalElements());
        org.junit.jupiter.api.Assertions.assertEquals(4, page.getTotalPages());
        org.junit.jupiter.api.Assertions.assertEquals(5, page.getNumberOfElements());
        org.junit.jupiter.api.Assertions.assertEquals(3, page.getNumber());
        org.junit.jupiter.api.Assertions.assertTrue(page.isLast());

        Page<SaleListResponseDto> outOfRange = saleService.searchSales(
                SaleSearchCondition.builder().keyword("match").sort(SaleSort.LATEST).build(),
                PageRequest.of(4, 10));
        org.junit.jupiter.api.Assertions.assertTrue(outOfRange.getContent().isEmpty());
        org.junit.jupiter.api.Assertions.assertEquals(35, outOfRange.getTotalElements());
        org.junit.jupiter.api.Assertions.assertEquals(4, outOfRange.getTotalPages());
        org.junit.jupiter.api.Assertions.assertEquals(4, outOfRange.getNumber());
        org.junit.jupiter.api.Assertions.assertEquals(10, outOfRange.getSize());
        org.junit.jupiter.api.Assertions.assertFalse(outOfRange.isFirst());
        org.junit.jupiter.api.Assertions.assertTrue(outOfRange.isLast());
        org.junit.jupiter.api.Assertions.assertFalse(outOfRange.hasNext());
        org.junit.jupiter.api.Assertions.assertTrue(outOfRange.hasPrevious());
    }

    @Test
    @DisplayName("필터 결과가 없으면 totalElements 0으로 빈 페이지를 반환한다")
    void searchSales_emptyFilteredResult() {
        List<Sale> candidates = List.of(Sale.builder().sellerId(1L).gifticonId(1L)
                .originalPrice(100).salePrice(80).build());
        given(saleRepository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(Sort.class)))
                .willReturn(candidates);
        given(manageClient.getGifticons(any())).willReturn(Map.of(1L, GifticonResponse.builder()
                .gifticonId(1L).brandName("Brand").productName("other").build()));

        Page<SaleListResponseDto> page = saleService.searchSales(
                SaleSearchCondition.builder().keyword("missing").sort(SaleSort.LATEST).build(),
                PageRequest.of(0, 10));

        org.junit.jupiter.api.Assertions.assertEquals(0, page.getTotalElements());
        org.junit.jupiter.api.Assertions.assertEquals(0, page.getTotalPages());
        org.junit.jupiter.api.Assertions.assertTrue(page.getContent().isEmpty());
    }

    @Test
    @DisplayName("키워드·카테고리·브랜드 필터는 함께 적용되고 null/ALL 조건은 결과를 제한하지 않는다")
    void searchSales_combinesMemoryFilters() {
        List<Sale> candidates = List.of(
                saleWithGifticon(1L), saleWithGifticon(2L), saleWithGifticon(3L));
        given(saleRepository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(Sort.class)))
                .willReturn(candidates);
        given(manageClient.getGifticons(any())).willReturn(Map.of(
                1L, gifticon(1L, "Brand A", "coffee", "CAFE"),
                2L, gifticon(2L, "Brand A", "coffee", "CONVENIENCE"),
                3L, gifticon(3L, "Brand B", "coffee", "CAFE")));

        Page<SaleListResponseDto> page = saleService.searchSales(
                SaleSearchCondition.builder().keyword("coffee").category(SaleCategory.CAFE)
                        .brand("brand a").sort(SaleSort.LATEST).build(), PageRequest.of(0, 10));

        org.junit.jupiter.api.Assertions.assertEquals(1, page.getTotalElements());
        org.junit.jupiter.api.Assertions.assertEquals("Brand A", page.getContent().get(0).getBrandName());
        org.junit.jupiter.api.Assertions.assertEquals(1, page.getTotalPages());
        org.junit.jupiter.api.Assertions.assertTrue(page.isFirst());
        org.junit.jupiter.api.Assertions.assertTrue(page.isLast());
    }

    @Test
    @DisplayName("필터가 없는 검색은 DB 페이지네이션과 전체 개수를 유지한다")
    void searchSales_unfilteredKeepsDatabasePage() {
        List<Sale> sales = List.of(Sale.builder().sellerId(1L).gifticonId(1L)
                .originalPrice(100).salePrice(80).build());
        given(saleRepository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(org.springframework.data.domain.Pageable.class)))
                .willReturn(new org.springframework.data.domain.PageImpl<>(sales, PageRequest.of(8, 10), 81));
        given(manageClient.getGifticons(any())).willReturn(Map.of(1L, GifticonResponse.builder()
                .gifticonId(1L).brandName("Brand").productName("product").build()));

        Page<SaleListResponseDto> page = saleService.searchSales(
                SaleSearchCondition.builder().sort(SaleSort.LATEST).category(SaleCategory.ALL).build(),
                PageRequest.of(8, 10));

        org.junit.jupiter.api.Assertions.assertEquals(81, page.getTotalElements());
        org.junit.jupiter.api.Assertions.assertEquals(9, page.getTotalPages());
        org.junit.jupiter.api.Assertions.assertEquals(8, page.getNumber());
        org.junit.jupiter.api.Assertions.assertTrue(page.isLast());
    }

    @Test
    @DisplayName("거리순은 DB 페이지 밖 후보까지 정렬하고 동일 브랜드의 최소 매장 거리를 사용한다")
    @SuppressWarnings("unchecked")
    void searchSales_distanceSortsAllCandidatesUsingBrandMinimumDistance() {
        List<Sale> candidates = List.of(
                Sale.builder().sellerId(1L).gifticonId(1L).originalPrice(100).salePrice(80).build(),
                Sale.builder().sellerId(1L).gifticonId(2L).originalPrice(100).salePrice(80).build());
        given(saleRepository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(Sort.class)))
                .willReturn(candidates);
        given(manageClient.getGifticons(any())).willReturn(Map.of(
                1L, GifticonResponse.builder().gifticonId(1L).brandName("Brand A").productName("nearby").build(),
                2L, GifticonResponse.builder().gifticonId(2L).brandName("Brand B").productName("farther").build()));

        GeoOperations<String, String> geoOperations = org.mockito.Mockito.mock(GeoOperations.class);
        given(redisTemplate.opsForGeo()).willReturn(geoOperations);
        GeoResults<RedisGeoCommands.GeoLocation<String>> geoResults = new GeoResults<>(List.of(
                new GeoResult<>(new RedisGeoCommands.GeoLocation<>("store-a1", new Point(0, 0)), new Distance(1, Metrics.KILOMETERS)),
                new GeoResult<>(new RedisGeoCommands.GeoLocation<>("store-a2", new Point(0, 0)), new Distance(0.2, Metrics.KILOMETERS)),
                new GeoResult<>(new RedisGeoCommands.GeoLocation<>("store-b", new Point(0, 0)), new Distance(0.5, Metrics.KILOMETERS))));
        given(geoOperations.search(eq("stores:geo"),
                any(org.springframework.data.redis.domain.geo.GeoReference.class), any(Distance.class),
                any(RedisGeoCommands.GeoSearchCommandArgs.class))).willReturn(geoResults);
        given(redisTemplate.executePipelined(any(RedisCallback.class))).willReturn(List.of("Brand A", "Brand A", "Brand B"));

        Page<SaleListResponseDto> page = saleService.searchSales(
                SaleSearchCondition.builder().sort(SaleSort.DISTANCE).latitude(0.0).longitude(0.0).build(),
                PageRequest.of(0, 1));

        org.junit.jupiter.api.Assertions.assertEquals(2, page.getTotalElements());
        org.junit.jupiter.api.Assertions.assertEquals("nearby", page.getContent().get(0).getProductName());
        verify(manageClient).getGifticons(eq(List.of(1L, 2L)));
    }

    @Test
    @DisplayName("잘못된 좌표는 Redis GEO를 호출하지 않고 일반 DB 페이지 검색으로 처리한다")
    void searchSales_invalidCoordinatesFallBackToDatabasePage() {
        List<Sale> sales = List.of(Sale.builder().sellerId(1L).gifticonId(1L)
                .originalPrice(100).salePrice(80).build());
        given(saleRepository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(org.springframework.data.domain.Pageable.class)))
                .willReturn(new org.springframework.data.domain.PageImpl<>(sales, PageRequest.of(0, 1), 1));
        given(manageClient.getGifticons(any())).willReturn(Map.of(1L, GifticonResponse.builder()
                .gifticonId(1L).brandName("Brand").productName("product").build()));

        Page<SaleListResponseDto> page = saleService.searchSales(
                SaleSearchCondition.builder().sort(SaleSort.DISTANCE).latitude(91.0).longitude(0.0).build(),
                PageRequest.of(0, 1));

        org.junit.jupiter.api.Assertions.assertEquals(1, page.getTotalElements());
        org.junit.jupiter.api.Assertions.assertEquals(1, page.getContent().size());
        org.junit.jupiter.api.Assertions.assertTrue(page.isFirst());
        org.junit.jupiter.api.Assertions.assertTrue(page.isLast());
        org.junit.jupiter.api.Assertions.assertFalse(page.hasNext());
        org.junit.jupiter.api.Assertions.assertFalse(page.hasPrevious());
        verify(redisTemplate, never()).opsForGeo();
    }

    @Test
    @DisplayName("Redis GEO 검색 결과가 없으면 거리순 검색이 예외 없이 기존 후보 순서를 반환한다")
    @SuppressWarnings("unchecked")
    void searchSales_distanceSearchWithNoGeoResults() {
        List<Sale> candidates = List.of(Sale.builder().sellerId(1L).gifticonId(1L)
                .originalPrice(100).salePrice(80).build());
        given(saleRepository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(Sort.class)))
                .willReturn(candidates);
        given(manageClient.getGifticons(any())).willReturn(Map.of(1L, GifticonResponse.builder()
                .gifticonId(1L).brandName("Brand").productName("product").build()));
        GeoOperations<String, String> geoOperations = org.mockito.Mockito.mock(GeoOperations.class);
        given(redisTemplate.opsForGeo()).willReturn(geoOperations);
        given(geoOperations.search(eq("stores:geo"),
                any(org.springframework.data.redis.domain.geo.GeoReference.class), any(Distance.class),
                any(RedisGeoCommands.GeoSearchCommandArgs.class))).willReturn(null);

        Page<SaleListResponseDto> page = saleService.searchSales(
                SaleSearchCondition.builder().sort(SaleSort.DISTANCE).latitude(0.0).longitude(0.0).build(),
                PageRequest.of(0, 10));

        org.junit.jupiter.api.Assertions.assertEquals(1, page.getTotalElements());
        org.junit.jupiter.api.Assertions.assertEquals("product", page.getContent().get(0).getProductName());
        verify(redisTemplate, never()).executePipelined(any(RedisCallback.class));
    }

    @Test
    @DisplayName("동거리 결과는 최신 등록순, GEO에 없는 브랜드는 뒤에서 최신 등록순으로 정렬한다")
    @SuppressWarnings("unchecked")
    void searchSales_distanceTiesAndMissingBrandsKeepTieBreakOrder() throws Exception {
        Sale brandA = saleWithGifticon(1L);
        Sale brandB = saleWithGifticon(2L);
        Sale missingOlder = saleWithGifticon(3L);
        Sale missingNewer = saleWithGifticon(4L);
        setCreatedAt(brandA, LocalDateTime.of(2026, 1, 1, 0, 0));
        setCreatedAt(brandB, LocalDateTime.of(2026, 1, 2, 0, 0));
        setCreatedAt(missingOlder, LocalDateTime.of(2026, 1, 1, 0, 0));
        setCreatedAt(missingNewer, LocalDateTime.of(2026, 1, 3, 0, 0));
        given(saleRepository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(Sort.class)))
                .willReturn(List.of(brandA, brandB, missingOlder, missingNewer));
        given(manageClient.getGifticons(any())).willReturn(Map.of(
                1L, gifticon(1L, "Brand A", "A", "CAFE"),
                2L, gifticon(2L, "Brand B", "B", "CAFE"),
                3L, gifticon(3L, "Brand C", "C", "CAFE"),
                4L, gifticon(4L, "Brand D", "D", "CAFE")));
        GeoOperations<String, String> geoOperations = org.mockito.Mockito.mock(GeoOperations.class);
        given(redisTemplate.opsForGeo()).willReturn(geoOperations);
        given(geoOperations.search(eq("stores:geo"),
                any(org.springframework.data.redis.domain.geo.GeoReference.class), any(Distance.class),
                any(RedisGeoCommands.GeoSearchCommandArgs.class))).willReturn(new GeoResults<>(List.of(
                        new GeoResult<>(new RedisGeoCommands.GeoLocation<>("a", new Point(0, 0)), new Distance(0.5, Metrics.KILOMETERS)),
                        new GeoResult<>(new RedisGeoCommands.GeoLocation<>("b", new Point(0, 0)), new Distance(0.5, Metrics.KILOMETERS)))));
        given(redisTemplate.executePipelined(any(RedisCallback.class))).willReturn(List.of("Brand A", "Brand B"));

        Page<SaleListResponseDto> page = saleService.searchSales(
                SaleSearchCondition.builder().sort(SaleSort.DISTANCE).latitude(0.0).longitude(0.0).build(),
                PageRequest.of(0, 10));

        org.junit.jupiter.api.Assertions.assertEquals(List.of("B", "A", "D", "C"),
                page.getContent().stream().map(SaleListResponseDto::getProductName).toList());
        org.junit.jupiter.api.Assertions.assertEquals(4, page.getTotalElements());
    }

    private Sale saleWithGifticon(Long gifticonId) {
        return Sale.builder().sellerId(1L).gifticonId(gifticonId).originalPrice(100).salePrice(80).build();
    }

    private GifticonResponse gifticon(Long id, String brand, String product, String category) {
        return GifticonResponse.builder().gifticonId(id).brandName(brand).productName(product)
                .categoryName(category).build();
    }

    private void setCreatedAt(Sale sale, LocalDateTime createdAt) throws Exception {
        Field field = sale.getClass().getSuperclass().getDeclaredField("createdAt");
        field.setAccessible(true);
        field.set(sale, createdAt);
    }
}
