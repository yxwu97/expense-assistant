package expenseassistant.output;

import expenseassistant.casework.CaseJobs;
import expenseassistant.casework.CaseService;
import expenseassistant.casework.CaseService.CaseInfo;
import expenseassistant.draft.CaseView;
import expenseassistant.draft.DraftService;
import expenseassistant.intake.PathPolicy;
import expenseassistant.intake.ScanService;
import expenseassistant.intake.TypeInference.CaseType;
import expenseassistant.matching.ExpenseAmounts.Amount;
import expenseassistant.matching.ExpenseAmounts.Component;
import expenseassistant.matching.ExpenseMatcher.Evidence;
import expenseassistant.matching.ExpenseMatcher.Item;
import expenseassistant.matching.ExpenseMatcher.Link;
import expenseassistant.matching.ExpenseMatcher.Role;
import expenseassistant.platform.AppPaths;
import expenseassistant.recognition.PageParser;
import expenseassistant.recognition.PageResult;
import expenseassistant.recognition.PageResult.TripSegment;
import expenseassistant.recognition.RecognitionService;
import expenseassistant.store.Database;
import expenseassistant.support.SampleCorpus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TravelTaxiRowsTest {
    @TempDir Path scratch;

    @Test
    void splitsReconciledTripAndFallsBackAfterManualRouteOrAmountChanges() throws Exception {
        var services = services();
        var view = services.scan();
        var taxi = view.items().stream().filter(item -> "RIDE".equals(item.subtype())).findFirst().orElseThrow();
        var segmentRows = TravelTaxiRows.project(view);
        assertEquals(List.of(LocalDate.of(2026, 11, 12), LocalDate.of(2026, 11, 13)),
                segmentRows.stream().map(ExportSnapshot.ExpenseRow::startDate).toList());
        assertEquals(List.of(3430L, 3700L), segmentRows.stream().map(row -> row.amounts().get("TAXI")).toList());
        assertTrue(segmentRows.stream().allMatch(row -> row.fields().containsKey("origin")
                && row.fields().containsKey("destination")));
        assertEquals(segmentRows, ExportSnapshot.fromDraft(view).taxiRows());

        var route = services.drafts().apply(view.info().id(), view.info().revision(),
                List.of(new DraftService.SetField(taxi.id(), "route", "酒店至机场")));
        var manualRouteRows = TravelTaxiRows.project(route);
        assertEquals(1, manualRouteRows.size());
        assertEquals("酒店至机场", manualRouteRows.getFirst().fields().get("route"));
        assertEquals(7130L, manualRouteRows.getFirst().amounts().get("TAXI"));

        var amount = services.drafts().apply(route.info().id(), route.info().revision(), List.of(
                new DraftService.RestoreField(taxi.id(), "route"),
                new DraftService.SetAmount(taxi.id(), Component.TAXI, "CNY", 7100L, "人工核对")));
        var adjustedRows = TravelTaxiRows.project(amount);
        assertEquals(1, adjustedRows.size());
        assertEquals(7100L, adjustedRows.getFirst().amounts().get("TAXI"));
    }

    @Test
    void reopeningAfterClearAmountDoesNotCreateAnEmptyAnnex() throws Exception {
        var services = services();
        var view = services.scan();
        var taxi = view.items().stream().filter(item -> "RIDE".equals(item.subtype())).findFirst().orElseThrow();
        services.drafts().apply(view.info().id(), view.info().revision(),
                List.of(new DraftService.ClearAmount(taxi.id(), Component.TAXI)));

        var reopened = services.drafts().load(view.info().id());
        assertTrue(reopened.isAmountCleared(taxi.id(), Component.TAXI));
        assertTrue(TravelTaxiRows.project(reopened).isEmpty());
        assertTrue(ExportSnapshot.fromDraft(reopened).taxiRows().isEmpty());
    }

    @Test
    void includesUnconfirmedRideAndManuallyAssignedTaxiButSkipsOtherCaseTypes() {
        var ride = new Item("ride", "RIDE", null, null, "网约车", 1, Map.of(),
                Map.of(Component.TAXI, new Amount("18.10", "CNY", null, "待核对")), List.of("AMOUNT_NEEDS_REVIEW"));
        var manual = new Item("manual", "PARKING", null, null, "临时核对项", 2, Map.of("people", "2"),
                Map.of(Component.TAXI, new Amount(null, "CNY", 500L, "人工核对")), List.of());
        var rows = TravelTaxiRows.project(view(CaseType.TRAVEL, List.of(ride, manual)));
        assertEquals(List.of("ride", "manual"), rows.stream().map(ExportSnapshot.ExpenseRow::itemId).toList());
        assertTrue(rows.getFirst().amounts().isEmpty());
        assertEquals(500L, rows.getLast().amounts().get("TAXI"));
        assertEquals("2", rows.getLast().fields().get("people"));
        assertTrue(TravelTaxiRows.project(view(CaseType.TAXI, List.of(ride, manual))).isEmpty());
    }

    @Test
    void overflowingLegacySegmentsFallBackToTheConfirmedAmount() {
        var day = LocalDate.of(2026, 11, 12);
        var ride = new Item("ride", "RIDE", day, day, "网约车", 1, Map.of(),
                Map.of(Component.TAXI, new Amount("5.00", "CNY", 500L, "人工核对")), List.of());
        var segments = List.of(new TripSegment(day, day, "甲地", "乙地", Long.MAX_VALUE, null),
                new TripSegment(day, day, "乙地", "甲地", 1L, null));
        var page = new PageResult(1, PageResult.Kind.TRIP_STATEMENT, true,
                List.of(), segments, List.of(), List.of(), PageParser.VERSION);
        var evidence = new Evidence("trip", "trip", "trip-digest", "行程单.pdf", List.of(page));
        var source = new CaseView.Source(evidence.docId(), evidence.sha256(), evidence.relativePath(),
                List.of(evidence.relativePath()), false, null, evidence.pages(), List.of(evidence));
        var view = new CaseView(view(CaseType.TRAVEL, List.of()).info(), List.of(ride), List.of(source),
                List.of(new Link(ride.id(), evidence.unitId(), Role.SUPPORT, "历史关联")),
                List.of(), Set.of(), List.of(), List.of(), List.of(), List.of());

        var rows = TravelTaxiRows.project(view);
        assertEquals(1, rows.size());
        assertEquals(500L, rows.getFirst().amounts().get("TAXI"));
    }

    private CaseView view(CaseType type, List<Item> items) {
        var info = new CaseInfo("case", scratch, scratch.resolve("测试报销"), type, 1, "template", "rules", 1, null);
        return new CaseView(info, items, List.of(), List.of(), List.of(), Set.of(), List.of(), List.of(), List.of(), List.of());
    }

    private Services services() throws Exception {
        var app = new AppPaths(scratch, scratch.resolve("data"), scratch.resolve("cache"), scratch.resolve("output"));
        var batch = scratch.resolve("样本批次");
        SampleCorpus.verifyAndCopy(SampleCorpus.defaultSource(), batch);
        var database = Database.open(app.databaseFile());
        var jobs = new CaseJobs();
        var paths = new PathPolicy(database);
        var cases = new CaseService(database, paths);
        var drafts = new DraftService(database, jobs, RecognitionService.fromPaths(app));
        return new Services(cases.openCase(batch, batch.resolve("深圳出差-2026.11.12~13")),
                new ScanService(cases, paths, jobs), drafts);
    }

    private record Services(CaseInfo info, ScanService scans, DraftService drafts) {
        CaseView scan() {
            try (var ticket = scans.begin(info.id(), info.revision())) {
                return drafts.mergeScan(scans.scan(ticket));
            }
        }
    }
}
