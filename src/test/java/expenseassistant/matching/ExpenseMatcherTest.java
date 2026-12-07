package expenseassistant.matching;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import expenseassistant.intake.TypeInference.CaseType;
import expenseassistant.matching.ExpenseAmounts.Component;
import expenseassistant.matching.ExpenseMatcher.Evidence;
import expenseassistant.matching.ExpenseMatcher.Role;
import expenseassistant.recognition.PageResult;
import expenseassistant.recognition.PageResult.FieldCandidate;
import expenseassistant.recognition.PageResult.Kind;
import expenseassistant.recognition.PageResult.Method;
import expenseassistant.recognition.PageResult.SummaryReference;

import static org.junit.jupiter.api.Assertions.*;

class ExpenseMatcherTest {
    private final ExpenseMatcher matcher = new ExpenseMatcher();

    @Test
    void trailsWithDifferentOrdersStayIndependentEvenWithTheSameAmount() {
        var first = source("i1", "同名/滴滴电子发票-01.pdf", Kind.INVOICE, Map.of(
                "gross", "131.00", "currency", "CNY", "invoiceNumber", "10000000000000000001",
                "subtype", "DRIVER", "platform", "DIDI", "orderKey", "ORDER101"));
        var second = source("i2", "重名/滴滴电子发票-01.pdf", Kind.INVOICE, Map.of(
                "gross", "131.00", "currency", "CNY", "invoiceNumber", "10000000000000000002",
                "subtype", "DRIVER", "platform", "DIDI", "orderKey", "ORDER102"));
        var sameOrder = source("trip", "行程报销单-01.pdf", Kind.TRIP_STATEMENT, Map.of(
                "gross", "131.00", "currency", "CNY", "startDate", "2026-10-28", "endDate", "2026-10-29",
                "subtype", "DRIVER", "platform", "DIDI", "orderKey", "ORDER101"));
        var matched = matcher.propose("case", CaseType.TAXI, List.of(first, second, sameOrder), Map.of());
        assertEquals(26200L, ExpenseAmounts.confirmedTotal(CaseType.TAXI, matched.items()));
        assertEquals(2, matched.claims().size());
        assertEquals(1, matched.links().stream().filter(link -> link.role() == Role.SUPPORT).count());
        assertEquals(LocalDate.parse("2026-10-28"), matched.items().getFirst().startDate());
        assertNull(matched.items().getLast().startDate());
    }

    @Test
    void intercityTicketsKeepBusinessFieldsAndClaimEachInvoiceOnce() {
        var flightFields = Map.of("subtype", "FLIGHT", "origin", "宁波", "destination", "深圳",
                "startDate", "2026-11-12", "endDate", "2026-11-12", "invoiceDate", "2026-11-15",
                "invoiceNumber", "10000000000000000001", "gross", "796.00", "currency", "CNY");
        var flight = source("flight", "1机票.pdf", Kind.INVOICE, flightFields);
        var copy = source("copy", "2机票副本.pdf", Kind.INVOICE, flightFields);
        var rail = source("rail", "3车票.pdf", Kind.INVOICE,
                Map.of("subtype", "RAIL", "origin", "深圳", "destination", "宁波",
                        "startDate", "2026-11-13", "endDate", "2026-11-13", "invoiceDate", "2026-11-15",
                        "invoiceNumber", "10000000000000000002", "gross", "200.00", "currency", "CNY"));

        var matched = matcher.propose("case", CaseType.TRAVEL, List.of(flight, copy, rail), Map.of());
        assertEquals(2, matched.items().size());
        var outbound = matched.items().getFirst();
        var inbound = matched.items().getLast();
        assertEquals(LocalDate.parse("2026-11-12"), outbound.startDate());
        assertEquals(LocalDate.parse("2026-11-13"), inbound.endDate());
        assertEquals(Map.of("origin", "宁波", "destination", "深圳", "vehicle", "飞机"), outbound.fields());
        assertEquals(Map.of("origin", "深圳", "destination", "宁波", "vehicle", "火车"), inbound.fields());
        assertEquals(Long.valueOf(99600), ExpenseAmounts.confirmedTotal(CaseType.TRAVEL, matched.items()));
        assertEquals(List.of(Component.TRANSPORT, Component.TRANSPORT), matched.claims().stream()
                .map(ExpenseMatcher.Claim::component).toList());
        assertEquals(java.util.Set.of(copy.unitId()), matched.duplicates());
    }

    @Test
    void incompleteTicketDoesNotUseTheFilenameOrInvoiceDateAsTravelEvidence() {
        var flight = source("flight", "宁波-深圳-2026.11.15.pdf", Kind.INVOICE, Map.of("subtype", "FLIGHT", "origin", "宁波",
                "invoiceDate", "2026-11-15", "invoiceNumber", "10000000000000000001", "gross", "796.00", "currency", "CNY"));
        var matched = matcher.propose("case", CaseType.TRAVEL, List.of(flight), Map.of());
        var item = matched.items().getFirst();
        assertEquals(Map.of("origin", "宁波", "vehicle", "飞机"), item.fields());
        assertNull(item.startDate());
        assertNull(item.endDate());
        assertTrue(item.reviewReasons().contains("BUSINESS_DATE_MISSING"));
        assertEquals(Long.valueOf(79600), item.amounts().get(Component.TRANSPORT).confirmedMinor());
    }

    @Test
    void invoiceAtTwoTripSegmentsContributesItsFaceOnlyOnce() {
        String ticket = "10000000000000000003";
        var invoice = source("i", "1.pdf", Kind.INVOICE,
                Map.of("gross", "113.90", "currency", "CNY", "invoiceNumber", ticket, "subtype", "TOLL"));
        var fields = Map.of("summaryKey", "100000232424", "gross", "113.90", "currency", "CNY",
                "startDate", "2026-11-03", "endDate", "2026-11-03", "subtype", "TOLL");
        var one = source("summary-1", "汇总单票据.pdf", Kind.TOLL_SUMMARY_INVOICES, fields,
                List.of(new SummaryReference(ticket, 11390L, null)));
        var two = source("summary-2", "汇总单行程.pdf", Kind.TOLL_SUMMARY_TRIPS, fields,
                List.of(new SummaryReference(ticket, 11390L, 5636L), new SummaryReference(ticket, null, 5754L)));
        var matched = matcher.propose("case", CaseType.TRAVEL, List.of(invoice, one, two), Map.of());
        assertEquals(11390L, ExpenseAmounts.confirmedTotal(CaseType.TRAVEL, matched.items()));
        assertEquals(1, matched.claims().size());
        assertEquals(3, matched.links().size());
        var missing = matcher.propose("case", CaseType.TRAVEL, List.of(one, two), Map.of());
        assertNull(ExpenseAmounts.confirmedTotal(CaseType.TRAVEL, missing.items()));
        assertTrue(missing.items().getFirst().reviewReasons().contains("TOLL_RECONCILIATION_REQUIRED"));
    }

    @Test
    void conflictingVersionsOfOneInvoiceRemainUnconfirmed() {
        var keys = Map.of("currency", "CNY", "invoiceNumber", "10000000000000000001", "subtype", "MEAL");
        var aKeys = new java.util.HashMap<>(keys);
        aKeys.put("gross", "12.35");
        var bKeys = new java.util.HashMap<>(keys);
        bKeys.put("gross", "12.36");
        var a = source("a", "a.pdf", Kind.INVOICE, aKeys);
        var b = source("b", "b.pdf", Kind.INVOICE, bKeys);
        var matched = matcher.propose("case", CaseType.ENTERTAINMENT, List.of(a, b), Map.of());
        assertNull(ExpenseAmounts.confirmedTotal(CaseType.ENTERTAINMENT, matched.items()));
        assertEquals(1, matched.items().size());
        assertTrue(matched.items().getFirst().reviewReasons().contains("INVOICE_AMOUNT_CONFLICT"));
        assertEquals(2, matched.links().stream().filter(link -> link.role() == Role.PENDING).count());
    }

    @Test
    void usdRoundsEachReceiptToCentsAndChecksExcelPrecision() {
        assertEquals(34L, ExpenseAmounts.usdToCnyMinor("0.05"));
        assertEquals(0L, ExpenseAmounts.usdToCnyMinor("0.00"));
        assertEquals(67000L, ExpenseAmounts.usdToCnyMinor("100.00"));
        assertNull(ExpenseAmounts.usdToCnyMinor(null));
        for (String invalid : List.of("", "bad", "-1", "USD 1", "0.001", "1,000.00",
                "12345678901234.56", "10000000000000000000")) {
            assertNull(ExpenseAmounts.usdToCnyMinor(invalid), invalid);
        }
    }

    @Test
    void receiptsWithTheSameIssuerAndOrderCountOnceButDifferentKeysRemainIndependent() {
        var first = receipt("a", "Example Shop", "ORDER100", "USD", "100", "R-01");
        var duplicate = receipt("b", "example  shop", "ORDER100", "USD", "100.00", "R-02");
        var separate = receipt("c", "Example Shop", "ORDER200", "USD", "100.00", "R-01");
        var result = matcher.propose("case", CaseType.OTHER, List.of(first, duplicate, separate), Map.of());
        assertEquals(134000L, ExpenseAmounts.confirmedTotal(CaseType.OTHER, result.items()));
        assertTrue(result.claims().isEmpty());
        assertEquals(java.util.Set.of(duplicate.unitId()), result.duplicates());
        for (var item : result.items()) {
            assertTrue(item.reviewReasons().isEmpty());
            assertEquals("USD 100.00 × 6.7", item.amounts().get(Component.OTHER).basis());
        }
        assertTrue(result.links().stream().allMatch(link -> "USD 100.00 × 6.7".equals(link.basis())));
    }

    @Test
    void receiptsWithoutBusinessKeyAndSameKeyContradictionsRemainUnconfirmed() {
        var first = receipt("a", "Shop", null, "USD", "100.00", "R-01");
        for (var other : List.of(receipt("b", "Shop", null, "CNY", "100.00", "R-01"),
                receipt("b", "Shop", null, "USD", "101.00", "R-01"),
                receipt("b", "Shop", null, "USD", null, "R-01"))) {
            var conflict = matcher.propose("case", CaseType.OTHER, List.of(first, other), Map.of());
            assertEquals(1, conflict.items().size());
            assertNull(conflict.items().getFirst().amounts().get(Component.OTHER).confirmedMinor());
            assertEquals(List.of("RECEIPT_CONFLICT"), conflict.items().getFirst().reviewReasons());
            assertEquals(List.of(Role.PENDING, Role.PENDING), conflict.links().stream().map(ExpenseMatcher.Link::role).toList());
        }
        var unstable = receipt("x", null, "ORDER100", "USD", "100.00", null);
        var pending = matcher.propose("case", CaseType.OTHER, List.of(unstable), Map.of());
        assertEquals(ExpenseMatcher.stableId("case", "receipt:" + unstable.unitId()), pending.items().getFirst().id());
        assertEquals(List.of("CNY_CONFIRMATION_REQUIRED"), pending.items().getFirst().reviewReasons());
        assertNull(ExpenseAmounts.confirmedTotal(CaseType.OTHER, pending.items()));
    }

    @Test
    void usdInvoiceClaimsTheConvertedCentsAndTheSameNumberCannotChargeAcrossCurrencies() {
        var usd = foreignInvoice("a", "USD", "100");
        var copy = foreignInvoice("b", "USD", "100.00");
        var result = matcher.propose("case", CaseType.OTHER, List.of(usd, copy), Map.of());
        assertEquals(67000L, ExpenseAmounts.confirmedTotal(CaseType.OTHER, result.items()));
        assertNull(usd.amount());
        assertEquals(67000L, usd.usdMinor());
        assertEquals(67000L, result.claims().getFirst().minor());
        assertEquals("USD 100.00 × 6.7", result.links().getFirst().basis());
        assertEquals(java.util.Set.of(copy.unitId()), result.duplicates());
        var cny = foreignInvoice("c", "CNY", "100.00");
        var conflict = matcher.propose("case", CaseType.OTHER, List.of(usd, cny), Map.of());
        assertNull(ExpenseAmounts.confirmedTotal(CaseType.OTHER, conflict.items()));
        assertTrue(conflict.claims().isEmpty());
        assertTrue(conflict.items().getFirst().reviewReasons().contains("INVOICE_AMOUNT_CONFLICT"));
        assertEquals(List.of(Role.PENDING, Role.PENDING), conflict.links().stream().map(ExpenseMatcher.Link::role).toList());
    }

    private static Evidence receipt(String id, String issuer, String order, String currency, String amount, String number) {
        var fields = new java.util.LinkedHashMap<String, String>();
        fields.put("receiptDate", "2026-11-20");
        fields.put("receiptIssuer", issuer);
        fields.put("orderKey", order);
        fields.put("currency", currency);
        fields.put("gross", amount);
        fields.put("receiptNumber", number);
        fields.values().removeIf(java.util.Objects::isNull);
        return source(id, id + ".pdf", Kind.RECEIPT, fields);
    }

    private static Evidence foreignInvoice(String id, String currency, String amount) {
        return source(id, id + ".pdf", Kind.INVOICE, Map.of(
                "invoiceNumber", "10000000000000000001", "currency", currency, "gross", amount, "subtype", "MEAL"));
    }

    @Test
    void privateCarProposesOnlyTheSelectedRouteAndPreservesTheDeclaredDirection() {
        var selected = Map.of("selectedRouteDistanceKm", "12.35", "routeDistanceCandidateKm", "10.20");
        var one = source("one", "余姚-公司-单程-2026.11.18.jpg", Kind.MILEAGE, selected);
        var two = source("two", "杭州-宁波-往返-20261103.jpg", Kind.MILEAGE, selected);
        var uncertain = source("unknown", "杭州-宁波-20261104.jpg", Kind.MILEAGE,
                Map.of("distanceKm", "7", "routeDistanceCandidateKm", "12.35"));
        var matched = matcher.propose("case", CaseType.PRIVATE_CAR, List.of(one, two, uncertain), Map.of());
        assertEquals(List.of(LocalDate.parse("2026-11-03"), LocalDate.parse("2026-11-04"), LocalDate.parse("2026-11-18")),
                matched.items().stream().map(ExpenseMatcher.Item::startDate).toList());
        var roundTrip = matched.items().getFirst().fields();
        var single = matched.items().getLast().fields();
        assertEquals("往返", roundTrip.get("direction"));
        assertEquals("单程", single.get("direction"));
        assertEquals("12.35", roundTrip.get("rawDistanceKm"));
        assertEquals("24.70", ExpenseMatcher.mileageDistance(roundTrip.get("rawDistanceKm"), "往返").toPlainString());
        assertEquals("12.35", ExpenseMatcher.mileageDistance(single.get("rawDistanceKm"), "单程").toPlainString());
        assertEquals("12.35", ExpenseMatcher.mileageDistance(single.get("rawDistanceKm"), null).toPlainString());
        assertNull(matched.items().get(1).fields().get("rawDistanceKm"));
        assertTrue(matched.items().get(1).reviewReasons().contains("MILEAGE_NEEDS_REVIEW"));
        assertTrue(matched.items().stream().noneMatch(item -> item.fields().containsKey("distanceKm")));
        assertTrue(matched.links().stream().allMatch(link -> link.role() == Role.SUPPORT));
        assertTrue(matched.items().stream().allMatch(item -> !item.amounts().containsKey(Component.FUEL)));
        assertNull(ExpenseAmounts.confirmedTotal(CaseType.PRIVATE_CAR, matched.items()));
    }

    private static Evidence source(String id, String path, Kind kind, Map<String, String> fields) {
        return source(id, path, kind, fields, List.of());
    }

    @Test
    void hotelVouchersUseTheUniqueOrderKeyAcrossSameAmountInvoices() {
        var first = hotelInvoice("1", "住宿1.pdf", "ORDER101", "500.00", Map.of());
        var second = hotelInvoice("2", "住宿2.pdf", "ORDER102", "500.00", Map.of());
        var voucher = source("transfer", "付款凭证01.jpg", Kind.PAYMENT_VOUCHER,
                Map.of("orderKey", "ORDER102", "gross", "500.00", "currency", "CNY"));
        var ambiguous = source("ambiguous", "付款凭证02.jpg", Kind.PAYMENT_VOUCHER,
                Map.of("subtype", "HOTEL", "gross", "500.00", "currency", "CNY"));
        var result = matcher.propose("case", CaseType.TRAVEL, List.of(first, second, voucher, ambiguous), Map.of());
        String selected = result.links().stream().filter(link -> link.unitId().equals(second.unitId()))
                .findFirst().orElseThrow().itemId();
        assertEquals(List.of(new ExpenseMatcher.Link(selected, voucher.unitId(), Role.SUPPORT, "住宿付款凭证")),
                result.links().stream().filter(link -> link.role() == Role.SUPPORT).toList());
        assertEquals(2, result.claims().size());
        assertEquals(100000L, ExpenseAmounts.confirmedTotal(CaseType.TRAVEL, result.items()));
    }

    @Test
    void uniqueHotelUsesOnlyEligiblePaymentTailOrTheStatedInvoiceFilenameAmount() {
        var invoice = hotelInvoice("1", "住宿票-365元.pdf", null, "364.65", Map.of());
        var namedAmount = hotelInvoice("2", "住宿票-370元.pdf", null, "364.65", Map.of());
        var atBoundary = transfer("one-yuan", "账单详情01.jpg", "365.65");
        var exceeded = transfer("over-cap", "账单详情02.jpg", "365.66");
        var lower = transfer("lower", "账单详情03.jpg", "364.64");
        var meal = source("meal", "付款凭证04.jpg", Kind.PAYMENT_VOUCHER,
                Map.of("gross", "365.00", "currency", "CNY", "voucherPurpose", "OTHER"));
        var ride = transfer("ride", "打车付款凭证05.jpg", "365.00");
        var wrong = transfer("wrong", "付款凭证06.jpg", "88.00");
        var exactSample = transfer("sample", "付款凭证07.jpg", "365.00");
        var eligibleName = transfer("filename", "付款凭证08.jpg", "370.00");
        var result = matcher.propose("case", CaseType.TRAVEL,
                List.of(invoice, atBoundary, exceeded, lower, meal, ride, wrong, exactSample), Map.of());
        assertEquals(Set.of(atBoundary.unitId(), exactSample.unitId()), supportUnits(result));
        assertEquals(36465L, ExpenseAmounts.confirmedTotal(CaseType.TRAVEL, result.items()));
        assertEquals(1, result.claims().size());
        assertEquals(Set.of(eligibleName.unitId()), supportUnits(matcher.propose("case", CaseType.TRAVEL,
                List.of(namedAmount, eligibleName), Map.of())));
        assertTrue(matcher.propose("case", CaseType.TRAVEL, List.of(meal, ride, wrong), Map.of()).items().isEmpty());
    }

    @Test
    void unknownImagesUseTheDedicatedNameAndAvailableHotelEvidence() {
        var invoice = hotelInvoice("1", "住宿1.pdf", null, "500.00", Map.of());
        var named = source("named", "付款凭证01.jpg", Kind.UNKNOWN, Map.of());
        var unreadableMeal = source("meal", "付款凭证02.jpg", Kind.UNKNOWN, Map.of("voucherPurpose", "OTHER"));
        var differentlyNamed = source("unnamed", "无用途说明03.jpg", Kind.UNKNOWN, Map.of());
        var pdf = source("pdf", "付款凭证04.pdf", Kind.UNKNOWN, Map.of());
        var hotel = source("hotel", "酒店付款凭证05.png", Kind.UNKNOWN, Map.of());
        var otherPending = source("other", "待核对机票.pdf", Kind.INVOICE, Map.of("subtype", "FLIGHT"));
        assertEquals(Set.of(named.unitId(), hotel.unitId()), supportUnits(matcher.propose("case", CaseType.TRAVEL,
                List.of(invoice, named, unreadableMeal, differentlyNamed, pdf, hotel), Map.of())));
        assertEquals(Set.of(hotel.unitId()), supportUnits(matcher.propose("case", CaseType.TRAVEL,
                List.of(invoice, named, hotel, otherPending), Map.of())));
        var unnamedHotel = matcher.propose("case", CaseType.TRAVEL, List.of(hotel), Map.of());
        assertNull(unnamedHotel.items().getFirst().amounts().get(Component.HOTEL).confirmedMinor());
    }

    @Test
    void sameOrderPendingStayKeepsDistinctScreensAndIgnoresOnlyByteCopies() {
        var fields = Map.of("subtype", "HOTEL", "orderKey", "ORDER103", "gross", "758.60", "currency", "CNY",
                "nights", "2", "startDate", "2026-12-02", "endDate", "2026-12-04");
        var booking = source("booking", "订单1.jpg", Kind.PAYMENT_VOUCHER, fields);
        var payment = source("payment", "订单2.jpg", Kind.PAYMENT_VOUCHER,
                Map.of("orderKey", "ORDER103", "gross", "758.60", "currency", "CNY"));
        var copy = new Evidence("copy", "copy", booking.sha256(), "订单3.jpg", booking.pages());
        var result = matcher.propose("case", CaseType.TRAVEL, List.of(booking, payment, copy), Map.of());
        var item = result.items().getFirst();
        assertEquals(1, result.items().size());
        assertEquals(ExpenseMatcher.stableId("case", "payment-voucher:ORDER103"), item.id());
        assertEquals("758.60", item.amounts().get(Component.HOTEL).faceValue());
        assertNull(item.amounts().get(Component.HOTEL).confirmedMinor());
        assertTrue(item.reviewReasons().contains("AMOUNT_NEEDS_REVIEW"));
        assertEquals("2", item.fields().get("nights"));
        assertEquals(LocalDate.parse("2026-12-02"), item.startDate());
        assertEquals(Set.of(booking.unitId(), payment.unitId()), supportUnits(result));
        assertEquals(Set.of(copy.unitId()), result.duplicates());
        assertTrue(result.claims().isEmpty());
        assertTrue(matcher.propose("case", CaseType.OTHER, List.of(booking, payment), Map.of()).items().isEmpty());
    }

    @Test
    void conflictingPaymentFieldsStayBlankAndInvoiceFieldsRemainAuthoritative() {
        var booking = source("booking", "订单1.jpg", Kind.PAYMENT_VOUCHER, Map.of(
                "subtype", "HOTEL", "orderKey", "ORDER103", "nights", "2", "startDate", "2026-12-02"));
        var agreeing = source("agreeing", "订单2.jpg", Kind.PAYMENT_VOUCHER, Map.of(
                "subtype", "HOTEL", "orderKey", "ORDER103", "nights", "2", "startDate", "2026-12-02"));
        var conflict = source("conflict", "订单3.jpg", Kind.PAYMENT_VOUCHER, Map.of(
                "subtype", "HOTEL", "orderKey", "ORDER103", "nights", "3", "startDate", "2026-12-03"));
        var agreed = matcher.propose("case", CaseType.TRAVEL, List.of(booking, agreeing), Map.of());
        assertEquals("2", agreed.items().getFirst().fields().get("nights"));
        assertEquals(Set.of(booking.unitId(), agreeing.unitId()), supportUnits(agreed));
        var pending = matcher.propose("case", CaseType.TRAVEL, List.of(booking, conflict), Map.of());
        assertNull(pending.items().getFirst().fields().get("nights"));
        assertNull(pending.items().getFirst().startDate());
        assertEquals(Set.of(booking.unitId(), conflict.unitId()), supportUnits(pending));
        var invoice = hotelInvoice("1", "住宿1.pdf", "ORDER103", "500.00",
                Map.of("nights", "1", "startDate", "2026-12-02", "endDate", "2026-12-04"));
        var billed = matcher.propose("case", CaseType.TRAVEL, List.of(invoice, booking, conflict), Map.of());
        assertEquals("1", billed.items().getFirst().fields().get("nights"));
        assertEquals(LocalDate.parse("2026-12-02"), billed.items().getFirst().startDate());
        assertEquals(LocalDate.parse("2026-12-04"), billed.items().getFirst().endDate());
        assertEquals(Set.of(booking.unitId()), supportUnits(billed));

        var checkoutOnly = hotelInvoice("2", "住宿2.pdf", "ORDER103", "500.00", Map.of("endDate", "2026-12-02"));
        var contradictoryArrival = matcher.propose("case", CaseType.TRAVEL, List.of(checkoutOnly, conflict), Map.of());
        assertTrue(supportUnits(contradictoryArrival).isEmpty());
    }

    private static Set<String> supportUnits(ExpenseMatcher.MatchResult result) {
        return result.links().stream().filter(link -> link.role() == Role.SUPPORT)
                .map(ExpenseMatcher.Link::unitId).collect(java.util.stream.Collectors.toSet());
    }

    private static Evidence transfer(String id, String path, String gross) {
        return source(id, path, Kind.PAYMENT_VOUCHER, Map.of("gross", gross, "currency", "CNY"));
    }

    private static Evidence hotelInvoice(String id, String path, String order, String gross, Map<String, String> other) {
        var fields = new LinkedHashMap<>(other);
        fields.put("subtype", "HOTEL");
        fields.put("gross", gross);
        fields.put("currency", "CNY");
        fields.put("invoiceNumber", "1000000000000000000" + id);
        if (order != null) fields.put("orderKey", order);
        return source(id, path, Kind.INVOICE, fields);
    }

    private static Evidence source(String id, String path, Kind kind, Map<String, String> fields,
                                   List<SummaryReference> references) {
        var candidates = fields.entrySet().stream().map(field -> new FieldCandidate(field.getKey(), field.getValue(),
                field.getValue(), Method.PDF_TEXT, null, "受控夹具")).toList();
        var page = new PageResult(1, kind, true, candidates, List.of(), references, List.of(), "1");
        return new Evidence("unit-" + id, "doc-" + id, "hash-" + id, path, List.of(page));
    }
}
