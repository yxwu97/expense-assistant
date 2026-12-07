package expenseassistant.ui;

import java.awt.image.BufferedImage;

import javax.imageio.ImageIO;

import expenseassistant.casework.CaseJobs;
import expenseassistant.casework.CaseService;
import expenseassistant.draft.CaseView;
import expenseassistant.draft.DraftService;
import expenseassistant.intake.PathPolicy;
import expenseassistant.intake.ScanService;
import expenseassistant.matching.ExpenseAmounts.Component;
import expenseassistant.matching.ExpenseMatcher.Item;
import expenseassistant.matching.ExpenseMatcher.Role;
import expenseassistant.output.AttachmentLayout;
import expenseassistant.output.ExportService;
import expenseassistant.output.ExportSnapshot;
import expenseassistant.output.ExportSnapshot.Layout;
import expenseassistant.output.TemplateArchive;
import expenseassistant.output.TemplateCatalog;
import expenseassistant.output.WordWriter;
import expenseassistant.platform.AppPaths;
import expenseassistant.platform.AppVersion;
import expenseassistant.platform.ReimburserSettings;
import expenseassistant.platform.WpsLauncher;
import expenseassistant.recognition.AttachmentImages;
import expenseassistant.recognition.AttachmentImages.CropMode;
import expenseassistant.recognition.PageImages;
import expenseassistant.recognition.PageParser;
import expenseassistant.recognition.RecognitionService;
import expenseassistant.store.Database;
import expenseassistant.support.FxTestSession;
import expenseassistant.support.ReceiptFixtures;
import expenseassistant.support.SampleCorpus;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.DialogPane;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.image.ImageView;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.model.XWPFHeaderFooterPolicy;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class WorkbenchFlowIT {
    @TempDir Path temporary;

    @Test
    void editsDefaultReimburserWithoutOpeningACaseAndRestoresItOnRestart() throws Exception {
        var first = services();
        try (var fixture = show(first)) {
            var workbench = fixture.workbench;
            openReimburserSettings(workbench);
            FxTestSession.runOnFxThread(() -> {
                assertEquals("请选择报销目录", label(workbench, "expense-case-path").getText());
                assertEquals("", reimburserField().getText());
                reimburserField().replaceText(0, 0, "测试\n甲");
                assertTrue(settingsButton("expense-reimburser-save").isDisabled());
                assertTrue(settingsControl("expense-reimburser-validation", Label.class).getText().contains("一行"));
            });
            saveReimburser(workbench, "  测试甲  ");
            openReimburserSettings(workbench);
            cancelReimburserEdit("测试甲", "取消的名字");
            assertEquals("测试甲", first.reimburser.load());
        }

        var restarted = services();
        try (var fixture = show(restarted)) {
            var workbench = fixture.workbench;
            openReimburserSettings(workbench);
            FxTestSession.runOnFxThread(() -> {
                assertEquals("测试甲", reimburserField().getText());
                settingsButton("expense-reimburser-clear").fire();
                assertEquals("", reimburserField().getText());
                settingsButton("expense-reimburser-save").fire();
            });
            awaitSavedReimburser(workbench);
        }

        try (var fixture = show(services())) {
            openReimburserSettings(fixture.workbench);
            cancelReimburserEdit("", "另一个取消的名字");
        }
        assertNull(services().reimburser.load());
    }

    @Test
    void opensSettingsForManualRepairAfterReadingDamagedContent() throws Exception {
        var service = services();
        Path invalid = temporary.resolve("app data/reimburser.txt");
        Files.writeString(invalid, "损坏\n内容");
        try (var fixture = show(service)) {
            openReimburserSettings(fixture.workbench);
            cancelReimburserEdit("", "取消的名字");
            assertEquals("损坏\n内容", Files.readString(invalid));
            openReimburserSettings(fixture.workbench);
            saveReimburser(fixture.workbench, "恢复的姓名");
        }
        assertEquals("恢复的姓名", service.reimburser.load());
    }

    @Test
    void scansHungzhouPublishesCurrentVersionAndDisablesOldOutputsAfterEdit() throws Exception {
        Path batch = temporary.resolve("受控批次");
        SampleCorpus.verifyAndCopy(SampleCorpus.defaultSource(), batch);
        var service = services();
        try (var fixture = show(service)) {
            var workbench = fixture.workbench;
            Path folder = batch.resolve("杭州出差-2026.11.03");
            FxTestSession.runOnFxThread(() -> {
                assertAppVersion(workbench);
                assertTrue(button(workbench, "expense-generate").isDisabled());
                assertTrue(button(workbench, "expense-open-excel").isDisabled());
                workbench.selectCase(folder);
                assertTrue(button(workbench, "expense-choose").isDisabled());
                assertTrue(button(workbench, "expense-cancel").isVisible());
            });
            await(() -> !button(workbench, "expense-generate").isDisabled());
            var info = service.cases.openCase(batch, folder);
            openReimburserSettings(workbench);
            saveReimburser(workbench, "测试报销人甲");
            FxTestSession.runOnFxThread(() -> {
                assertEquals("¥158.79", label(workbench, "expense-total").getText());
                assertAppVersion(workbench);
                assertEquals(2, ((TableView<?>) workbench.lookup("#expense-rows")).getItems().size());
                assertFalse(((ComboBox<?>) workbench.lookup("#expense-document")).getItems().isEmpty());
                button(workbench, "expense-generate").fire();
                assertTrue(button(workbench, "expense-choose").isDisabled());
            });
            await(() -> !button(workbench, "expense-open-excel").isDisabled());
            var firstExport = service.exports.history(info.id()).getFirst();
            assertPairedOutput(service, firstExport, "测试报销人甲");
            var published = regenerateWithReimburser(service, workbench, firstExport);
            assertEquals(ExportService.State.SUCCEEDED, published.state());
            FxTestSession.runOnFxThread(() -> {
                assertFalse(button(workbench, "expense-open-word").isDisabled());
                assertEquals("已生成 · 修订 " + published.revision(), label(workbench, "expense-export-status").getText());
            });
            Path generatedWord = published.file(ExportService.FileKind.DOCX).path();
            byte[] originalWord = Files.readAllBytes(generatedWord);
            Files.writeString(generatedWord, "controlled external edit");
            FxTestSession.runOnFxThread(workbench::refreshOutputs);
            await(() -> button(workbench, "expense-open-word").isDisabled()
                    && !button(workbench, "expense-open-excel").isDisabled());
            Files.write(generatedWord, originalWord);
            FxTestSession.runOnFxThread(workbench::refreshOutputs);
            await(() -> !button(workbench, "expense-open-word").isDisabled());

            var draft = service.drafts.load(info.id());
            var page = draft.attachments().getFirst();
            FxTestSession.runOnFxThread(() -> workbench.save(new EvidenceEditor.Edit(
                    List.of(new DraftService.SetCaption(page.docId(), page.sourcePage(), "与原件已核对")), "附件说明 · 与原件已核对")));
            await(() -> !workbench.busy() && label(workbench, "expense-export-status").getText().contains("草稿已更新"));
            FxTestSession.runOnFxThread(() -> {
                assertAppVersion(workbench);
                assertEquals("已保存修改", label(workbench, "expense-progress-text").getText());
                assertTrue(label(workbench, "expense-export-status").getText().endsWith("修订 " + published.revision()));
                assertTrue(button(workbench, "expense-open-excel").isDisabled());
                assertTrue(button(workbench, "expense-open-word").isDisabled());
                assertFalse(button(workbench, "expense-history").isDisabled());
                assertEquals("生成历史", button(workbench, "expense-history").getText());
            });
            assertEquals(info.revision() + 1, service.drafts.load(info.id()).info().revision());
            assertTrue(Files.isRegularFile(service.exports.verifiedFile(published.exportId(), ExportService.FileKind.XLSX)));
            assertReimburserInAnotherCase(workbench, Files.createDirectory(batch.resolve("另一个报销目录")));
        }
    }

    private static ExportService.Record regenerateWithReimburser(Services service, Workbench workbench,
                                                                ExportService.Record old) throws Exception {
        openReimburserSettings(workbench);
        FxTestSession.runOnFxThread(() -> assertEquals("测试报销人甲", reimburserField().getText()));
        saveReimburser(workbench, "测试报销人乙");
        assertEquals(old.revision(), service.drafts.load(old.caseId()).info().revision());
        assertEquals(old, service.exports.history(old.caseId()).getFirst());
        assertPairedOutput(service, old, "测试报销人甲");

        FxTestSession.runOnFxThread(() -> button(workbench, "expense-generate").fire());
        await(() -> !button(workbench, "expense-open-excel").isDisabled());
        var updated = service.exports.history(old.caseId()).getFirst();
        assertNotEquals(old.exportId(), updated.exportId());
        assertEquals(old.revision(), updated.revision());
        assertPairedOutput(service, updated, "测试报销人乙");
        assertPairedOutput(service, old, "测试报销人甲");
        return updated;
    }

    private static void assertReimburserInAnotherCase(Workbench workbench, Path folder) throws Exception {
        FxTestSession.runOnFxThread(() -> workbench.selectCase(folder));
        await(() -> !workbench.busy() && folder.getFileName().toString()
                .equals(label(workbench, "expense-case-path").getText()));
        openReimburserSettings(workbench);
        cancelReimburserEdit("测试报销人乙", "取消的名字");
    }

    private static void assertPairedOutput(Services service, ExportService.Record record, String expectedName)
            throws Exception {
        Path excel = service.exports.verifiedFile(record.exportId(), ExportService.FileKind.XLSX);
        Path word = service.exports.verifiedFile(record.exportId(), ExportService.FileKind.DOCX);
        assertEquals(record.file(ExportService.FileKind.XLSX).path(), excel);
        assertEquals(record.file(ExportService.FileKind.DOCX).path(), word);
        try (var excelInput = Files.newInputStream(excel); var book = new XSSFWorkbook(excelInput);
             var wordInput = Files.newInputStream(word); var document = new XWPFDocument(wordInput)) {
            assertEquals(expectedName, book.getSheetAt(0).getRow(12).getCell(2).getStringCellValue());
            var footer = new XWPFHeaderFooterPolicy(document).getDefaultFooter();
            assertNotNull(footer);
            var instructions = footer.getParagraphs().getFirst().getRuns().stream()
                    .flatMap(run -> run.getCTR().getInstrTextList().stream())
                    .map(field -> field.getStringValue().strip()).toList();
            assertEquals(List.of("PAGE", "NUMPAGES"), instructions);
        }
    }

    @Test
    void controlledUsdReceiptsDisplayTheirConvertedRowsAndTotal() throws Exception {
        Path folder = Files.createDirectory(temporary.resolve("其他报销"));
        ReceiptFixtures.receipt(folder.resolve("1.pdf"), "Example Shop", "REC-001", "USD 100.00");
        ReceiptFixtures.receipt(folder.resolve("2.pdf"), "Example Shop", "REC-002", "US$100.00");
        var service = services();
        try (var fixture = show(service)) {
            var workbench = fixture.workbench;
            FxTestSession.runOnFxThread(() -> workbench.selectCase(folder));
            await(() -> !workbench.busy() && "¥1340.00".equals(label(workbench, "expense-total").getText()));
            FxTestSession.runOnFxThread(() -> {
                var rows = (TableView<?>) workbench.lookup("#expense-rows");
                assertEquals(2, rows.getItems().size());
                var amount = rows.getColumns().stream().filter(column -> "人民币".equals(column.getText()))
                        .findFirst().orElseThrow();
                for (int index = 0; index < 2; index++) {
                    assertEquals("¥670.00", amount.getCellObservableValue(index).getValue());
                    assertEquals("已核对", rowStatus(workbench, index));
                }
            });
        }
    }

    @Test
    void mileageReviewExplainsUnavailableDistanceAndManualCorrectionKeepsTheOcrEvidence() throws Exception {
        var folder = Files.createDirectory(temporary.resolve("私车公用"));
        var image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        assertTrue(ImageIO.write(image, "png", folder.resolve("甲-乙-20261101.png").toFile()));
        image.setRGB(32, 32, 0x4477FF);
        assertTrue(ImageIO.write(image, "png", folder.resolve("甲-乙-20261102.png").toFile()));
        var service = services();
        var info = service.cases.openCase(folder);
        CaseView scanned;
        try (var ticket = service.scan.begin(info.id(), info.revision())) {
            scanned = service.drafts.mergeScan(service.scan.scan(ticket));
        }
        controlledMileageEvidence(service.database, scanned);
        var review = service.drafts.apply(info.id(), scanned.info().revision(), List.of());
        try (var fixture = show(service)) {
            var workbench = fixture.workbench;
            FxTestSession.runOnFxThread(() -> {
                workbench.render(review);
                assertEquals("路线里程待核对", rowStatus(workbench, 0));
                assertEquals("公里数超出精度", rowStatus(workbench, 1));
                assertTrue(hasEvidenceText(workbench, "路线里程待核对，可重扫或补录"));
                assertTrue(hasEvidenceText(workbench, "候选路线里程（公里）"));
                assertEquals("—", label(workbench, "expense-total").getText());
                workbench.save(new EvidenceEditor.Edit(List.of(new DraftService.SetField(
                        review.items().getFirst().id(), "distanceKm", "20")), "确认里程 20 公里"));
            });
            await(() -> !workbench.busy() && "¥18.00".equals(label(workbench, "expense-total").getText()));
            FxTestSession.runOnFxThread(() -> {
                assertEquals("已核对", rowStatus(workbench, 0));
                assertEquals("公里数超出精度", rowStatus(workbench, 1));
                assertTrue(hasEvidenceText(workbench, "路线里程待核对，可重扫或补录"));
                assertTrue(hasEvidenceText(workbench, "候选路线里程（公里）"));
            });
        }
    }

    @Test
    void hotelNightStatusFollowsConfirmedBlankAndRestoredValues() throws Exception {
        Path batch = temporary.resolve("受控批次");
        SampleCorpus.verifyAndCopy(SampleCorpus.defaultSource(), batch);
        var service = services();
        var folder = batch.resolve("深圳出差-2026.11.12~13");
        Files.delete(folder.resolve("付款凭证01.jpg"));
        var info = service.cases.openCase(batch, folder);
        CaseView review;
        try (var ticket = service.scan.begin(info.id(), info.revision())) {
            review = service.drafts.mergeScan(service.scan.scan(ticket));
        }
        var hotel = review.items().stream().filter(row -> "HOTEL".equals(row.subtype())).findFirst().orElseThrow();
        int row = review.items().indexOf(hotel);
        try (var fixture = show(service)) {
            var workbench = fixture.workbench;
            FxTestSession.runOnFxThread(() -> {
                workbench.render(review);
                assertEquals("住宿天数待核对", rowStatus(workbench, row));
            });
            saveHotelNights(workbench, new DraftService.SetField(hotel.id(), "nights", "1"));
            assertEquals("1", service.drafts.load(info.id()).items().get(row).fields().get("nights"));
            FxTestSession.runOnFxThread(() -> assertNotEquals("住宿天数待核对", rowStatus(workbench, row)));

            saveHotelNights(workbench, new DraftService.SetField(hotel.id(), "nights", null));
            assertNull(service.drafts.load(info.id()).items().get(row).fields().get("nights"));
            FxTestSession.runOnFxThread(() -> assertNotEquals("住宿天数待核对", rowStatus(workbench, row)));

            saveHotelNights(workbench, new DraftService.RestoreField(hotel.id(), "nights"));
            FxTestSession.runOnFxThread(() -> assertEquals("住宿天数待核对", rowStatus(workbench, row)));
        }
    }

    @Test
    void travelWorkbenchSharesTheAnnexPredicateAndEditsPeopleAndVoucherAttachments() throws Exception {
        Path batch = temporary.resolve("受控批次");
        SampleCorpus.verifyAndCopy(SampleCorpus.defaultSource(), batch);
        var service = services();
        var folder = batch.resolve("深圳出差-2026.11.12~13");
        try (var fixture = show(service)) {
            var workbench = fixture.workbench;
            FxTestSession.runOnFxThread(() -> workbench.selectCase(folder));
            await(() -> !button(workbench, "expense-generate").isDisabled());
            String id = service.cases.openCase(batch, folder).id();
            assertTravelTemplate(workbench, true);
            FxTestSession.runOnFxThread(() -> assertEquals("¥2472.30", label(workbench, "expense-total").getText()));
            openReimburserSettings(workbench);
            saveReimburser(workbench, "测试报销人");
            verifyVoucherControls(workbench, service, id);

            selectExpense(workbench, "RIDE");
            editTaxiAmountAction(workbench, "明确留空");
            var cleared = service.drafts.load(id);
            String ride = cleared.items().stream().filter(item -> "RIDE".equals(item.subtype()))
                    .findFirst().orElseThrow().id();
            assertTrue(cleared.isAmountCleared(ride, Component.TAXI));
            assertFalse(cleared.overrides().stream().anyMatch(value -> "route".equals(value.fieldKey())));
            FxTestSession.runOnFxThread(() -> workbench.render(service.drafts.load(id)));
            assertTravelTemplate(workbench, false);
            var single = exportTravel(workbench, service, id);
            try (var excel = Files.newInputStream(single.file(ExportService.FileKind.XLSX).path());
                 var book = new XSSFWorkbook(excel)) {
                assertEquals(1, book.getNumberOfSheets());
            }

            selectExpense(workbench, "RIDE");
            editTaxiAmountAction(workbench, "恢复识别值");
            assertTravelTemplate(workbench, true);
            openEditor(workbench, "expense-edit", "field-people");
            FxTestSession.runOnFxThread(() -> {
                var people = settingsControl("field-people", TextField.class);
                people.setText("2");
                saveDialog((DialogPane) people.getScene().getRoot());
            });
            awaitDraftSaved(workbench);
            var record = exportTravel(workbench, service, id);
            assertTravelPair(service, record);
        }
    }

    @Test
    void rescanDropsDeletedRideAndGeneratesHotelOnlyFromTheWorkbench() throws Exception {
        Path batch = temporary.resolve("受控批次");
        SampleCorpus.verifyAndCopy(SampleCorpus.defaultSource(), batch);
        Path folder = SampleCorpus.copyOriginalHangzhouCase(batch);
        var service = services();
        service.reimburser.save("测试报销人");
        try (var fixture = show(service)) {
            var workbench = fixture.workbench;
            FxTestSession.runOnFxThread(() -> workbench.selectCase(folder));
            await(() -> !button(workbench, "expense-generate").isDisabled());
            String id = service.cases.openCase(batch, folder).id();
            selectExpense(workbench, "RIDE");
            editRideDates(workbench, "2026-10-21");
            assertEquals(LocalDate.of(2026, 10, 21), service.drafts.load(id).items().stream()
                    .filter(row -> "RIDE".equals(row.subtype())).findFirst().orElseThrow().startDate());
            assertTravelTemplate(workbench, true);

            Files.delete(folder.resolve("滴滴电子发票-杭州-01.pdf"));
            Files.delete(folder.resolve("行程报销单-杭州-01.pdf"));
            Files.copy(batch.resolve("杭州出差-2026.10.21/付款凭证02.jpg"), folder.resolve("付款凭证02.jpg"));
            FxTestSession.runOnFxThread(() -> button(workbench, "expense-rescan").fire());
            await(() -> !workbench.busy() && "扫描完成 · 2 份凭证".equals(label(workbench, "expense-progress-text").getText()));
            FxTestSession.runOnFxThread(() -> {
                var rows = (TableView<?>) workbench.lookup("#expense-rows");
                assertEquals(List.of("住宿"), rows.getItems().stream().map(row -> ((Item) row).description()).toList());
                assertEquals("¥364.65", label(workbench, "expense-total").getText());
                assertFalse(label(workbench, "expense-pending").getText().contains("原件异常"));
                assertFalse(button(workbench, "expense-generate").isDisabled());
            });
            assertTravelTemplate(workbench, false);
            assertHotelOnlyPair(service, exportTravel(workbench, service, id));
        }
    }

    private static void editRideDates(Workbench workbench, String date) throws Exception {
        openEditor(workbench, "expense-edit", "field-startDate");
        FxTestSession.runOnFxThread(() -> {
            var start = settingsControl("field-startDate", TextField.class);
            start.setText(date);
            settingsControl("field-endDate", TextField.class).setText(date);
            saveDialog((DialogPane) start.getScene().getRoot());
        });
        awaitDraftSaved(workbench);
    }

    private static void assertHotelOnlyPair(Services service, ExportService.Record record) throws Exception {
        assertEquals(ExportService.State.SUCCEEDED, record.state(), record.message());
        assertPairedOutput(service, record, "测试报销人");
        try (var excel = Files.newInputStream(record.file(ExportService.FileKind.XLSX).path());
             var book = new XSSFWorkbook(excel)) {
            assertEquals(1, book.getNumberOfSheets());
            assertEquals("1、差旅费明细表-空白", book.getSheetName(0));
        }
        var snapshot = ExportSnapshot.fromDraft(service.drafts.load(record.caseId()), "测试报销人");
        assertEquals(2, snapshot.pages().size());
        assertEquals(1, AttachmentLayout.paginate(snapshot.pages()).size());
        new WordWriter().verify(snapshot, service.exports.verifiedFile(record.exportId(), ExportService.FileKind.DOCX));
    }

    private static void verifyVoucherControls(Workbench workbench, Services service, String id) throws Exception {
        selectExpense(workbench, "HOTEL");
        FxTestSession.runOnFxThread(() -> {
            var box = (ComboBox<?>) workbench.lookup("#expense-document");
            selectEvidence(box, "代订房费");
            assertTrue(label(workbench, "expense-evidence-detail").getText().contains("计费凭证"));
            selectEvidence(box, "付款凭证01.jpg");
            assertTrue(label(workbench, "expense-evidence-detail").getText().contains("佐证"));
        });
        editVoucherLayout(workbench, Layout.FULL_PAGE, "已核对住宿付款测试说明");
        var edited = voucher(service.drafts.load(id));
        assertEquals(Layout.FULL_PAGE, edited.layout());
        assertEquals("已核对住宿付款测试说明", edited.caption());
        editVoucherLayout(workbench, Layout.TWO_PER_PAGE, null);

        saveVoucherLinkDialog(workbench);
        assertEquals(Role.PENDING, voucher(service.drafts.load(id)).role());
        FxTestSession.runOnFxThread(() -> {
            unassignedEvidence(workbench).fire();
            selectEvidence((ComboBox<?>) workbench.lookup("#expense-document"), "付款凭证01.jpg");
        });
        saveVoucherLinkDialog(workbench);
        assertEquals(Role.SUPPORT, voucher(service.drafts.load(id)).role());
        FxTestSession.runOnFxThread(() -> unassignedEvidence(workbench).fire());
    }

    private static ToggleButton unassignedEvidence(Workbench workbench) {
        return workbench.lookupAll(".toggle-button").stream().filter(ToggleButton.class::isInstance)
                .map(ToggleButton.class::cast).filter(button -> "待处理凭证".equals(button.getText()))
                .findFirst().orElseThrow();
    }

    private static void editVoucherLayout(Workbench workbench, Layout layout, String caption) throws Exception {
        openEditor(workbench, "expense-attachment-edit", "attachment-caption");
        FxTestSession.runOnFxThread(() -> {
            var input = settingsControl("attachment-caption", TextField.class);
            var grid = (GridPane) input.getParent();
            var automatic = grid.getChildren().stream().filter(CheckBox.class::isInstance).map(CheckBox.class::cast)
                    .filter(box -> "使用自动说明".equals(box.getText())).findFirst().orElseThrow();
            var choices = grid.getChildren().stream().filter(ComboBox.class::isInstance).map(node -> (ComboBox<?>) node)
                    .findFirst().orElseThrow();
            assertFalse(choices.isDisabled());
            selectChoice(choices, layout);
            automatic.setSelected(caption == null);
            if (caption != null) input.setText(caption);
            saveDialog((DialogPane) input.getScene().getRoot());
        });
        awaitDraftSaved(workbench);
    }

    private static void saveVoucherLinkDialog(Workbench workbench) throws Exception {
        FxTestSession.runOnFxThread(() -> Platform.runLater(() -> button(workbench, "expense-link").fire()));
        await(() -> dialogPane("核对凭证关联") != null);
        FxTestSession.runOnFxThread(() -> saveDialog(dialogPane("核对凭证关联")));
        awaitDraftSaved(workbench);
    }

    private static DialogPane dialogPane(String title) {
        return Window.getWindows().stream().filter(window -> window instanceof Stage stage && title.equals(stage.getTitle()))
                .map(Window::getScene).filter(Objects::nonNull).map(Scene::getRoot)
                .filter(DialogPane.class::isInstance).map(DialogPane.class::cast).findFirst().orElse(null);
    }

    @SuppressWarnings("unchecked")
    private static void selectExpense(Workbench workbench, String subtype) throws Exception {
        FxTestSession.runOnFxThread(() -> {
            var rows = (TableView<Item>) workbench.lookup("#expense-rows");
            var item = rows.getItems().stream().filter(row -> subtype.equals(row.subtype())).findFirst().orElseThrow();
            rows.getSelectionModel().select(item);
        });
    }

    private static void editTaxiAmountAction(Workbench workbench, String action) throws Exception {
        openEditor(workbench, "expense-edit", "amount-TAXI");
        FxTestSession.runOnFxThread(() -> {
            var amount = settingsControl("amount-TAXI", TextField.class);
            var grid = (GridPane) amount.getParent();
            var choices = grid.getChildren().stream().filter(ComboBox.class::isInstance)
                    .filter(node -> Objects.equals(GridPane.getRowIndex(amount), GridPane.getRowIndex(node)))
                    .map(node -> (ComboBox<?>) node).findFirst().orElseThrow();
            selectChoice(choices, action);
            saveDialog((DialogPane) amount.getScene().getRoot());
        });
        awaitDraftSaved(workbench);
    }

    private static void selectChoice(ComboBox<?> choices, Object value) {
        for (int index = 0; index < choices.getItems().size(); index++) {
            var item = choices.getItems().get(index);
            if (value.equals(item) || value.equals(item.toString())) {
                choices.getSelectionModel().select(index);
                return;
            }
        }
        fail("缺少编辑选项 " + value);
    }

    private static void openEditor(Workbench workbench, String buttonId, String fieldId) throws Exception {
        FxTestSession.runOnFxThread(() -> Platform.runLater(() -> button(workbench, buttonId).fire()));
        await(() -> settingsControl(fieldId, TextField.class) != null);
    }

    private static void saveDialog(DialogPane pane) {
        var save = pane.getButtonTypes().stream().filter(type -> type.getButtonData() == ButtonBar.ButtonData.OK_DONE)
                .findFirst().orElseThrow();
        ((Button) pane.lookupButton(save)).fire();
    }

    private static void awaitDraftSaved(Workbench workbench) throws Exception {
        await(() -> !workbench.busy() && "已保存修改".equals(label(workbench, "expense-progress-text").getText()));
    }

    private static void assertTravelTemplate(Workbench workbench, boolean annex) throws Exception {
        FxTestSession.runOnFxThread(() -> {
            assertEquals("1、差旅费明细表-空白" + (annex ? " + 4、的士费用明细表" : ""),
                    label(workbench, "expense-template").getText());
            assertEquals(annex, label(workbench, "expense-policy").getText().contains("明细附表"));
        });
    }

    private static ExportService.Record exportTravel(Workbench workbench, Services service, String id) throws Exception {
        await(() -> !button(workbench, "expense-generate").isDisabled());
        FxTestSession.runOnFxThread(() -> button(workbench, "expense-generate").fire());
        await(() -> !button(workbench, "expense-open-excel").isDisabled()
                && !button(workbench, "expense-open-word").isDisabled());
        return service.exports.history(id).getFirst();
    }

    private static ExportSnapshot.AttachmentPage voucher(CaseView view) {
        return view.attachments().stream().filter(page -> "付款凭证01.jpg".equals(page.relativePath()))
                .findFirst().orElseThrow();
    }

    private static void assertTravelPair(Services service, ExportService.Record record) throws Exception {
        var view = service.drafts.load(record.caseId());
        var ride = view.items().stream().filter(item -> "RIDE".equals(item.subtype())).findFirst().orElseThrow();
        assertEquals("2", ride.fields().get("people"));
        assertFalse(view.overrides().stream().anyMatch(value -> "route".equals(value.fieldKey())));
        assertPairedOutput(service, record, "测试报销人");
        try (var excel = Files.newInputStream(record.file(ExportService.FileKind.XLSX).path());
             var book = new XSSFWorkbook(excel)) {
            assertEquals(2, book.getNumberOfSheets());
            var annex = book.getSheet("4、的士费用明细表");
            assertEquals(2.0, annex.getRow(3).getCell(3).getNumericCellValue());
            assertEquals(2.0, annex.getRow(4).getCell(3).getNumericCellValue());
            assertEquals("测试报销人", annex.getRow(13).getCell(2).getStringCellValue());
        }
        var payment = voucher(view);
        int index = view.attachments().indexOf(payment);
        assertTrue(index > 0 && view.attachments().get(index - 1).relativePath().contains("代订房费"));
        assertEquals(CropMode.NONE, payment.cropMode());
        assertEquals(Layout.TWO_PER_PAGE, payment.layout());
        var snapshot = ExportSnapshot.fromDraft(view, "测试报销人");
        assertEquals(6, snapshot.pages().size());
        new WordWriter().verify(snapshot, service.exports.verifiedFile(record.exportId(), ExportService.FileKind.DOCX));
    }

    private static void saveHotelNights(Workbench workbench, DraftService.Change change) throws Exception {
        FxTestSession.runOnFxThread(() -> workbench.save(new EvidenceEditor.Edit(List.of(change), "核对住宿天数")));
        awaitDraftSaved(workbench);
    }

    private static void controlledMileageEvidence(Database database, CaseView view) {
        database.transaction(connection -> {
            try (var page = connection.prepareStatement("UPDATE document_page SET kind='MILEAGE', warnings=? WHERE doc_id=?");
                 var field = connection.prepareStatement("""
                         INSERT INTO field_candidate(candidate_id,case_id,doc_id,page_no,key,raw,normalized,method,validation,parser_version)
                             VALUES(?,?,?,1,?,?,?,'OCR','受控 OCR 结果',?)
                         """)) {
                for (int index = 0; index < view.sources().size(); index++) {
                    var doc = view.sources().get(index).docId();
                    boolean selected = index != 0;
                    page.setString(1, "{\"version\":\"" + PageParser.VERSION + "\",\"warnings\":"
                            + (selected ? "[]" : "[\"MILEAGE_NEEDS_REVIEW\"]") + "}");
                    page.setString(2, doc);
                    page.executeUpdate();
                    String value = selected ? "0.1234567890123456" : "12.35";
                    field.setString(1, doc);
                    field.setString(2, view.info().id());
                    field.setString(3, doc);
                    field.setString(4, selected ? "selectedRouteDistanceKm" : "routeDistanceCandidateKm");
                    field.setString(5, value + "公里");
                    field.setString(6, value);
                    field.setString(7, PageParser.VERSION);
                    field.executeUpdate();
                }
            }
            return null;
        });
    }

    private static Object rowStatus(Workbench workbench, int index) {
        var rows = (TableView<?>) workbench.lookup("#expense-rows");
        return rows.getColumns().getLast().getCellObservableValue(index).getValue();
    }

    private static boolean hasEvidenceText(Workbench workbench, String expected) {
        var evidence = (ScrollPane) workbench.lookup("#expense-evidence-values");
        return ((VBox) evidence.getContent()).getChildren().stream()
                .anyMatch(node -> node instanceof Label label && label.getText().contains(expected));
    }

    @Test
    void oldProgressAndStaleEditCannotAdvanceTheDisplayedDraft() throws Exception {
        Path batch = temporary.resolve("受控批次");
        SampleCorpus.verifyAndCopy(SampleCorpus.defaultSource(), batch);
        var service = services();
        try (var fixture = show(service)) {
            var workbench = fixture.workbench;
            Path folder = batch.resolve("交通费");
            var existing = service.cases.openCase(batch, folder);
            FxTestSession.runOnFxThread(() -> {
                assertAppVersion(workbench);
                workbench.selectCase(folder);
            });
            await(() -> !workbench.busy() && "¥131.00".equals(label(workbench, "expense-total").getText()));
            var before = service.drafts.load(existing.id());
            var info = before.info();
            assertEquals(List.of("滴滴电子发票-代驾-01.pdf", "行程报销单-代驾-01.pdf"),
                    before.sources().stream().map(source -> source.relativePath()).sorted().toList());
            assertPreview(workbench, before, "行程报销单-代驾-01.pdf", CropMode.TRIP_STATEMENT);
            assertPreview(workbench, before, "滴滴电子发票-代驾-01.pdf", CropMode.NONE);
            var item = before.items().getFirst();
            var newer = service.drafts.apply(info.id(), info.revision(), List.of(new DraftService.SetField(item.id(), "note", "另一个窗口")));
            FxTestSession.runOnFxThread(() -> workbench.save(new EvidenceEditor.Edit(
                    List.of(new DraftService.SetField(item.id(), "note", "未提交")), "备注 · 未提交")));
            await(() -> !workbench.busy() && button(workbench, "expense-compare-edit").isVisible());
            FxTestSession.runOnFxThread(() -> {
                assertAppVersion(workbench);
                assertEquals("已重新加载 · 当前修订 " + newer.info().revision(),
                        label(workbench, "expense-progress-text").getText());
            });
            assertEquals(newer.info().revision(), service.drafts.load(info.id()).info().revision());
            assertEquals("另一个窗口", service.drafts.load(info.id()).items().getFirst().fields().get("note"));

            Path empty = Files.createDirectory(batch.resolve("空目录"));
            FxTestSession.runOnFxThread(() -> {
                fixture.stage.setWidth(620);
                workbench.selectCase(empty);
                workbench.handleProgress(new ScanService.Progress(info.id(), "old-job", "RECOGNIZE", 1, 1, "迟到凭证.pdf"));
                assertFalse(label(workbench, "expense-progress-text").getText().contains("迟到凭证"));
            });
            await(() -> !workbench.busy() && label(workbench, "expense-case-path").getText().equals("空目录"));
            await(() -> ((SplitPane) workbench.lookup("#expense-review")).getOrientation() == javafx.geometry.Orientation.VERTICAL);
            FxTestSession.runOnFxThread(() -> {
                assertAppVersion(workbench);
                workbench.handleProgress(new ScanService.Progress(info.id(), "old-job", "RECOGNIZE", 1, 1, "迟到凭证.pdf"));
                assertFalse(label(workbench, "expense-progress-text").getText().contains("迟到凭证"));
                assertTrue(button(workbench, "expense-generate").isDisabled());
                assertFalse(button(workbench, "expense-compare-edit").isVisible());
                assertEquals("—", label(workbench, "expense-total").getText());
                assertEquals("扫描结束，目录中没有可识别凭证。", label(workbench, "expense-progress-text").getText());
            });
        }
    }

    private static void assertPreview(Workbench workbench, CaseView view, String file, CropMode mode)
            throws Exception {
        var attachment = view.attachments().stream().filter(page -> page.relativePath().equals(file)).findFirst().orElseThrow();
        assertEquals(mode, attachment.cropMode());
        Path path = view.info().folder().resolve(file);
        var expected = AttachmentImages.render(path, attachment.sourcePage(), 105, mode);
        if (mode == CropMode.TRIP_STATEMENT) {
            assertTrue(expected.getHeight() < PageImages.render(path, attachment.sourcePage(), 105).getHeight());
        }
        FxTestSession.runOnFxThread(() -> selectEvidence((ComboBox<?>) workbench.lookup("#expense-document"), file));
        await(() -> {
            var image = ((ImageView) workbench.lookup("#expense-preview")).getImage();
            return image != null && image.getWidth() == expected.getWidth() && image.getHeight() == expected.getHeight();
        });
    }

    private static <T> void selectEvidence(ComboBox<T> box, String path) {
        var entry = box.getItems().stream().filter(item -> box.getConverter().toString(item).contains(path))
                .findFirst().orElseThrow();
        box.getSelectionModel().select(entry);
    }

    private Services services() {
        Path data = temporary.resolve("app data");
        var app = new AppPaths(temporary, data, temporary.resolve("app cache"), temporary.resolve("test outputs"));
        var database = Database.open(app.databaseFile());
        var jobs = new CaseJobs();
        var policy = new PathPolicy(database);
        var cases = new CaseService(database, policy);
        var scan = new ScanService(cases, policy, jobs);
        var drafts = new DraftService(database, jobs, RecognitionService.fromPaths(app));
        var archive = new TemplateArchive(data);
        archive.installBundled();
        var templates = new TemplateCatalog(archive);
        var reimburser = new ReimburserSettings(data);
        var exports = new ExportService(database, jobs, policy, templates, app, reimburser);
        return new Services(database, cases, scan, drafts, archive, templates, exports, reimburser);
    }

    private static Ui show(Services service) throws Exception {
        return FxTestSession.runOnFxThread(() -> {
            var stage = new Stage();
            var workbench = new Workbench(service.cases, service.scan, service.drafts,
                    new WpsLauncher(), service.exports, service.archive, service.templates, service.reimburser);
            stage.setScene(new Scene(workbench, 1050, 740));
            stage.show();
            return new Ui(stage, workbench);
        });
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long stop = System.nanoTime() + Duration.ofSeconds(35).toNanos();
        while (System.nanoTime() < stop) {
            if (FxTestSession.runOnFxThread(condition::getAsBoolean)) return;
            Thread.sleep(55);
        }
        fail("JavaFX control did not reach the expected state");
    }

    private static Button button(Workbench workbench, String id) { return (Button) workbench.lookup("#" + id); }
    private static Label label(Workbench workbench, String id) { return (Label) workbench.lookup("#" + id); }

    private static void openReimburserSettings(Workbench workbench) throws Exception {
        FxTestSession.runOnFxThread(() -> {
            var settings = button(workbench, "expense-reimburser-settings");
            assertFalse(settings.isDisabled());
            settings.fire();
            assertTrue(settings.isDisabled());
        });
        await(() -> reimburserField() != null);
    }

    private static void saveReimburser(Workbench workbench, String name) throws Exception {
        FxTestSession.runOnFxThread(() -> {
            reimburserField().setText(name);
            assertFalse(settingsButton("expense-reimburser-save").isDisabled());
            settingsButton("expense-reimburser-save").fire();
        });
        awaitSavedReimburser(workbench);
    }

    private static void awaitSavedReimburser(Workbench workbench) throws Exception {
        await(() -> reimburserField() == null && !workbench.busy()
                && "已保存报销人设置".equals(label(workbench, "expense-progress-text").getText()));
    }

    private static void cancelReimburserEdit(String expected, String newText) throws Exception {
        FxTestSession.runOnFxThread(() -> {
            assertEquals(expected, reimburserField().getText());
            reimburserField().setText(newText);
            settingsButton("expense-reimburser-cancel").fire();
        });
        await(() -> reimburserField() == null);
    }

    private static TextField reimburserField() {
        return settingsControl("expense-reimburser-name", TextField.class);
    }

    private static Button settingsButton(String id) { return settingsControl(id, Button.class); }

    private static <T extends Node> T settingsControl(String id, Class<T> type) {
        return Window.getWindows().stream().map(Window::getScene).filter(Objects::nonNull)
                .map(scene -> scene.lookup("#" + id))
                .filter(Objects::nonNull).map(type::cast).findFirst().orElse(null);
    }

    private static void assertAppVersion(Workbench workbench) {
        assertEquals("版本 " + AppVersion.value().orElseThrow(), label(workbench, "expense-app-version").getText());
        assertNull(workbench.lookup("#expense-revision"));
    }

    private record Services(Database database, CaseService cases, ScanService scan, DraftService drafts,
                            TemplateArchive archive, TemplateCatalog templates, ExportService exports,
                            ReimburserSettings reimburser) {}

    private record Ui(Stage stage, Workbench workbench) implements AutoCloseable {
        @Override public void close() throws Exception {
            FxTestSession.runOnFxThread(() -> {
                stage.close();
                workbench.close();
            });
        }
    }
}
