package app;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.concurrent.Task;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.control.cell.TextFieldTableCell;
import javafx.scene.image.ImageView;
import javafx.scene.image.WritableImage;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import javafx.scene.text.Font;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import okhttp3.*;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.PDFTextStripperByArea;
import org.apache.pdfbox.text.TextPosition;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.Base64;

public class Main extends Application {

    // ---------- Config / State ----------
    static final ObjectMapper M = new ObjectMapper();
    static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectTimeout(Duration.ofSeconds(30))
            .writeTimeout(Duration.ofMinutes(5))
            .readTimeout(Duration.ofMinutes(5))
            .callTimeout(Duration.ofMinutes(10)).build();
    static String OPENAI_KEY = "";
    static String MODEL = "gpt-4o-mini";
    // Cumulative token usage across the whole app session
    static final java.util.concurrent.atomic.AtomicLong TOTAL_PROMPT_TOKENS = new java.util.concurrent.atomic.AtomicLong();
    static final java.util.concurrent.atomic.AtomicLong TOTAL_COMPLETION_TOKENS = new java.util.concurrent.atomic.AtomicLong();

    // Stop / cancel tracking
    volatile boolean stopRequested = false;
    final java.util.Set<Process> activeProcesses =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    final java.util.Set<okhttp3.Call> activeCalls =
        java.util.concurrent.ConcurrentHashMap.newKeySet();
    static final float RENDER_SCALE = 1.6f;
    static boolean VISION_ENABLED = true;
    static int VISION_MAX_PAGES = 50;   // no hard cap — chunking handles it
    static float VISION_SCALE = 1.0f;
    static int VISION_CHUNK_SIZE = 3;  // pages per API call
    static boolean MARKER_ENABLED = true;
    static String MARKER_CMD = "marker_single";
    static boolean TATR_ENABLED = true;
    static String TATR_PYTHON = "python";  // override in .env to venv python
    static String WORKING_DIR = "";  // remembered PDF folder (also saved to .pdf_workdir)

    static final List<String> DEFAULT_COLUMNS = List.of(
            "Author", "Year", "Title", "Study Design", "Population", "Sample Size",
            "Intervention", "Comparator", "Outcomes", "Key Findings", "Limitations");

    static class PdfEntry {
        final String id;
        final String filename;
        final Path path;
        final PDDocument doc;
        final String fullText;
        volatile String markerText;   // populated async by Marker if available
        volatile String markerStatus = "pending";  // pending | running | done | failed | skipped
        volatile String tatrTablesMd;  // TATR tables formatted as Markdown
        volatile JsonNode tatrTablesJson;  // raw table data for display
        volatile String tatrStatus = "pending";
        PdfEntry(String id, String fn, Path p, PDDocument d, String t) {
            this.id = id; this.filename = fn; this.path = p; this.doc = d; this.fullText = t;
        }
        /** Best available text for LLM — prepend TATR tables if we have them, then Marker markdown or raw PDFBox text. */
        String bestText() {
            String base = markerText != null && !markerText.isBlank() ? markerText : fullText;
            if (tatrTablesMd != null && !tatrTablesMd.isBlank()) {
                return "## Tables extracted by Table Transformer\n" + tatrTablesMd +
                       "\n\n## Full document text\n" + base;
            }
            return base;
        }
    }

    final ObservableList<PdfEntry> pdfs = FXCollections.observableArrayList();
    final ObservableList<String> columns = FXCollections.observableArrayList(DEFAULT_COLUMNS);
    final ObservableList<Map<String, String>> rows = FXCollections.observableArrayList();

    PdfEntry activePdf;
    int currentPage = 0;
    String lastSelectedText = "";
    double[] lastDragRect = null;  // [x,y,w,h] in screen coords; null if no drag yet

    // Word positions on the currently-rendered page (PDF points, top-left origin)
    static class Word {
        final String text; final float x, y, w, h;
        Word(String t, float x, float y, float w, float h) { this.text=t; this.x=x; this.y=y; this.w=w; this.h=h; }
    }
    final List<Word> currentPageWords = new ArrayList<>();

    static class WordCollector extends PDFTextStripper {
        final List<Word> words = new ArrayList<>();
        private final StringBuilder cur = new StringBuilder();
        private float cx, cy, cw, ch;
        private boolean has;
        WordCollector() throws IOException {}
        @Override
        protected void writeString(String text, List<TextPosition> positions) throws IOException {
            for (TextPosition tp : positions) {
                String s = tp.getUnicode();
                if (s == null || s.isEmpty()) continue;
                char c0 = s.charAt(0);
                if (Character.isWhitespace(c0)) { flush(); continue; }
                float top = tp.getYDirAdj() - tp.getHeightDir();
                if (!has) {
                    cx = tp.getXDirAdj(); cy = top;
                    cw = tp.getWidthDirAdj(); ch = tp.getHeightDir();
                    cur.append(s); has = true;
                } else {
                    float endX = tp.getXDirAdj() + tp.getWidthDirAdj();
                    cw = endX - cx;
                    ch = Math.max(ch, tp.getHeightDir());
                    cur.append(s);
                }
            }
            flush();
        }
        private void flush() {
            if (has) {
                words.add(new Word(cur.toString(), cx, cy, cw, ch));
                cur.setLength(0); has = false;
            }
        }
    }

    // UI refs
    ImageView pageView;
    Pane pageOverlay;
    Label pageInfo;
    TableView<Map<String, String>> table;
    TabPane chatTabs;
    ListView<PdfEntry> pdfListView;
    Label workingDirLabel;

    // Clipboard for copy/paste
    enum ClipMode { CELL, ROW, COLUMN }
    ClipMode clipMode;
    String clipCellValue;                       // for CELL
    Map<String, String> clipRowData;            // for ROW (col -> value)
    Map<Integer, String> clipColumnData;        // for COLUMN (rowIndex -> value)
    String clipColumnName;                      // which column was copied

    // Layout refs
    SplitPane mainSplit;
    BorderPane leftPanel, centerPanel, rightPanel;
    final Map<Node, Stage> poppedStages = new HashMap<>();
    final Map<Node, Integer> originalIndex = new HashMap<>();

    // Chat sessions
    class ChatSession {
        final String title;
        final TextArea log = new TextArea();
        final TextArea input = new TextArea();
        final Label contextLabel = new Label("Context: 0 chars | 0 messages");
        final List<Map<String, String>> history = new ArrayList<>();
        ChatSession(String t) {
            this.title = t;
            log.setEditable(false); log.setWrapText(true);
            log.setFont(Font.font("Segoe UI", 12));
            input.setPrefRowCount(3); input.setWrapText(true);
            input.setPromptText("e.g. Extract the primary outcome from each paper");
            contextLabel.setStyle("-fx-text-fill: #888; -fx-font-size: 11;");
        }
        void updateContextDisplay() {
            long chars = history.stream()
                    .mapToLong(m -> m.getOrDefault("content", "").length())
                    .sum();
            // Include system prompt estimate (PDF text included in each call)
            long pdfChars = 0;
            for (PdfEntry p : pdfs) {
                String bt = p.bestText();
                pdfChars += Math.min(bt.length(), 30_000);
            }
            long totalChars = chars + pdfChars;
            long approxTokens = totalChars / 4; // rough estimate: 1 token ≈ 4 chars
            contextLabel.setText(String.format("Context: ~%,dk tokens | %d messages | %,dk chars (incl. PDF text)",
                    approxTokens / 1000, history.size(), totalChars / 1000));
        }
        void clearContext() {
            history.clear();
            log.clear();
            updateContextDisplay();
        }
    }
    int chatCounter = 1;

    // ---------- Entry ----------
    public static void main(String[] args) { launch(args); }

    @Override
    public void start(Stage stage) {
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            System.err.println("Uncaught in " + t.getName() + ": " + e.getMessage());
            e.printStackTrace();
            Platform.runLater(() -> appendChat("system", "Error: " + e.getMessage()));
        });
        loadEnv();

        leftPanel = buildLeft();
        centerPanel = buildCenter();
        rightPanel = buildRight();
        mainSplit = new SplitPane(leftPanel, centerPanel, rightPanel);
        mainSplit.setDividerPositions(0.34, 0.70);
        originalIndex.put(leftPanel, 0);
        originalIndex.put(centerPanel, 1);
        originalIndex.put(rightPanel, 2);

        Scene scene = new Scene(mainSplit, 1500, 900);
        stage.setTitle("Research Synthesis Tool");
        stage.setScene(scene);
        stage.show();

        loadWorkingDir(); // restore saved folder path

        if (OPENAI_KEY.isEmpty()) {
            appendChat("system", "Warning: OPENAI_API_KEY not found in .env. Extraction/chat will fail.");
        }
    }

    // ---------- Env loading ----------
    void loadEnv() {
        Path env = Paths.get(".env");
        if (!Files.exists(env)) return;
        try {
            for (String line : Files.readAllLines(env)) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                if (eq < 0) continue;
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                if (k.equals("OPENAI_API_KEY")) OPENAI_KEY = v;
                if (k.equals("OPENAI_MODEL")) MODEL = v;
                if (k.equals("PDF_VISION")) VISION_ENABLED = !v.equalsIgnoreCase("false");
                if (k.equals("PDF_VISION_MAX_PAGES")) try { VISION_MAX_PAGES = Integer.parseInt(v); } catch (Exception ignored) {}
                if (k.equals("PDF_VISION_SCALE")) try { VISION_SCALE = Float.parseFloat(v); } catch (Exception ignored) {}
                if (k.equals("MARKER_ENABLED")) MARKER_ENABLED = !v.equalsIgnoreCase("false");
                if (k.equals("MARKER_CMD")) MARKER_CMD = v;
                if (k.equals("PDF_VISION_CHUNK_SIZE")) try { VISION_CHUNK_SIZE = Integer.parseInt(v); } catch (Exception ignored) {}
                if (k.equals("TATR_ENABLED") || k.equals("PLUMBER_ENABLED")) TATR_ENABLED = !v.equalsIgnoreCase("false");
                if (k.equals("TATR_PYTHON") || k.equals("PLUMBER_PYTHON")) TATR_PYTHON = v;
            }
        } catch (IOException ignored) {}
    }

    // ---------- LEFT: PDFs + Viewer ----------
    BorderPane buildLeft() {
        BorderPane root = new BorderPane();

        HBox header = new HBox(8);
        header.setPadding(new Insets(6));
        header.setAlignment(Pos.CENTER_LEFT);
        header.setStyle("-fx-background-color: #f5f5f7; -fx-border-color: #ddd; -fx-border-width: 0 0 1 0;");
        Label title = new Label("PDFs");
        title.setStyle("-fx-font-weight: bold;");
        Button uploadBtn = new Button("Upload");
        uploadBtn.setOnAction(e -> onUpload());
        Button loadFolderBtn = new Button("Load Folder");
        loadFolderBtn.setOnAction(e -> onLoadFolder());
        workingDirLabel = new Label("");
        workingDirLabel.setStyle("-fx-text-fill: #666; -fx-font-size: 10;");
        Region sp0 = new Region(); HBox.setHgrow(sp0, Priority.ALWAYS);
        Button popBtn = new Button("⧉ Pop out");
        popBtn.setOnAction(e -> popOut(leftPanel, "PDFs"));
        header.getChildren().addAll(title, uploadBtn, loadFolderBtn, workingDirLabel, sp0, popBtn);

        pdfListView = new ListView<>(pdfs);
        pdfListView.setPrefHeight(160);
        pdfListView.setMinHeight(80);
        pdfListView.setStyle("-fx-border-color: #ccc; -fx-border-width: 0 0 1 0;");
        pdfListView.setCellFactory(lv -> new ListCell<>() {
            @Override protected void updateItem(PdfEntry item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setText(null);
                    setStyle("");
                } else {
                    String markerIcon = switch (item.markerStatus) {
                        case "done" -> "M✓";
                        case "running" -> "M⏳";
                        case "failed" -> "M✗";
                        default -> "";
                    };
                    String tatrIcon = switch (item.tatrStatus) {
                        case "done" -> "T✓";
                        case "running" -> "T⏳";
                        case "failed" -> "T✗";
                        default -> "";
                    };
                    String status = (markerIcon.isEmpty() && tatrIcon.isEmpty()) ? ""
                            : "  [" + markerIcon + (markerIcon.isEmpty() || tatrIcon.isEmpty() ? "" : " ") + tatrIcon + "]";
                    setText(item.filename + status);
                    setStyle(item == activePdf
                            ? "-fx-font-weight: bold; -fx-background-color: #dbeafe;"
                            : "");
                }
            }
        });
        pdfListView.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> {
            if (b != null) selectPdf(b);
        });
        // Show placeholder when no PDFs uploaded
        pdfListView.setPlaceholder(new Label("No PDFs uploaded.\nClick 'Upload' to add files."));

        // PDF viewer
        HBox toolbar = new HBox(6);
        toolbar.setPadding(new Insets(4));
        toolbar.setAlignment(Pos.CENTER_LEFT);
        toolbar.setStyle("-fx-background-color: #fafafa; -fx-border-color: #eee; -fx-border-width: 0 0 1 0;");
        Button prev = new Button("◀");
        Button next = new Button("▶");
        pageInfo = new Label("—");
        pageInfo.setMinWidth(70);
        pageInfo.setAlignment(Pos.CENTER);
        Button sendSel = new Button("↪ Send Selection → Cell");
        sendSel.setStyle("-fx-base: #2563eb;");
        Button clearHl = new Button("Clear Highlights");
        Button useMarker = new Button("Use Marker");
        useMarker.setStyle("-fx-base: #10b981;");
        Button useTatr = new Button("Use Table Transformer");
        useTatr.setStyle("-fx-base: #f59e0b;");
        Button viewTables = new Button("View Tables");
        prev.setOnAction(e -> gotoPage(currentPage - 1));
        next.setOnAction(e -> gotoPage(currentPage + 1));
        sendSel.setOnAction(e -> sendSelectionToCell());
        clearHl.setOnAction(e -> pageOverlay.getChildren().removeIf(n -> n instanceof Rectangle));
        Button sendPage = new Button("Send Current Page to Model");
        sendPage.setStyle("-fx-base: #7c3aed;");
        Button useDeplot = new Button("DePlot Chart");
        useDeplot.setStyle("-fx-base: #ec4899;");
        Button stopAll = new Button("■ STOP");
        stopAll.setStyle("-fx-base: #dc2626; -fx-text-fill: white; -fx-font-weight: bold;");
        stopAll.setOnAction(e -> stopAllRunning());
        useMarker.setOnAction(e -> runMarkerOnActive());
        useTatr.setOnAction(e -> runTatrOnActive());
        viewTables.setOnAction(e -> showExtractedTables());
        useDeplot.setOnAction(e -> runDeplotOnActive());
        sendPage.setOnAction(e -> sendCurrentPageToModel());
        toolbar.getChildren().addAll(prev, pageInfo, next, sendSel, clearHl, useMarker, useTatr, viewTables, useDeplot, sendPage, stopAll);

        pageView = new ImageView();
        pageView.setPreserveRatio(true);
        pageOverlay = new Pane();
        pageOverlay.setStyle("-fx-background-color: transparent;");
        pageOverlay.setPickOnBounds(true);
        StackPane viewerStack = new StackPane(pageView, pageOverlay);
        viewerStack.setAlignment(Pos.TOP_LEFT);
        wireDragSelect();

        ScrollPane sp = new ScrollPane(viewerStack);
        sp.setStyle("-fx-background: #555;");
        sp.setPannable(false);

        VBox leftBottom = new VBox(toolbar, sp);
        VBox.setVgrow(sp, Priority.ALWAYS);

        VBox all = new VBox(pdfListView, leftBottom);
        VBox.setVgrow(leftBottom, Priority.ALWAYS);

        root.setTop(header);
        root.setCenter(all);
        return root;
    }

    // ---------- CENTER: Spreadsheet ----------
    @SuppressWarnings({"unchecked","rawtypes"})
    BorderPane buildCenter() {
        BorderPane root = new BorderPane();

        HBox header = new HBox(6);
        header.setPadding(new Insets(6));
        header.setAlignment(Pos.CENTER_LEFT);
        header.setStyle("-fx-background-color: #f5f5f7; -fx-border-color: #ddd; -fx-border-width: 0 0 1 0;");
        Label title = new Label("Extraction Sheet");
        title.setStyle("-fx-font-weight: bold;");
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        Button addCol = new Button("+ Column");
        Button renameCol = new Button("Rename Col");
        Button delCol = new Button("Delete Col");
        Button autofillCell = new Button("Autofill Cell");
        autofillCell.setStyle("-fx-base: #10b981;");
        Button extractAll = new Button("Auto-Extract All");
        extractAll.setStyle("-fx-base: #2563eb;");
        Button exportBtn = new Button("Export .xlsx");
        MenuButton copyMenu = new MenuButton("Copy");
        MenuItem copyCellItem = new MenuItem("Copy Cell");
        MenuItem copyRowItem = new MenuItem("Copy Row");
        MenuItem copyColItem = new MenuItem("Copy Column");
        copyCellItem.setOnAction(e -> copyCell());
        copyRowItem.setOnAction(e -> copyRow());
        copyColItem.setOnAction(e -> copyColumn());
        copyMenu.getItems().addAll(copyCellItem, copyRowItem, copyColItem);

        MenuButton pasteMenu = new MenuButton("Paste");
        MenuItem pasteCellItem = new MenuItem("Paste Cell");
        MenuItem pasteDownItem = new MenuItem("Paste Down ↓");
        MenuItem pasteRowItem = new MenuItem("Paste Row");
        MenuItem pasteColItem = new MenuItem("Paste Column");
        pasteCellItem.setOnAction(e -> pasteCell());
        pasteDownItem.setOnAction(e -> pasteDown());
        pasteRowItem.setOnAction(e -> pasteRow());
        pasteColItem.setOnAction(e -> pasteColumn());
        pasteMenu.getItems().addAll(pasteCellItem, pasteDownItem, pasteRowItem, pasteColItem);

        Button addRow = new Button("+ Row");
        Button delRow = new Button("- Row");
        addCol.setOnAction(e -> addColumnPrompt());
        renameCol.setOnAction(e -> renameColumnPrompt());
        delCol.setOnAction(e -> deleteColumnPrompt());
        addRow.setOnAction(e -> addEmptyRow());
        delRow.setOnAction(e -> deleteSelectedRow());
        autofillCell.setOnAction(e -> autofillSelectedCell());
        Button autofillRow = new Button("Autofill Row");
        autofillRow.setStyle("-fx-base: #10b981;");
        autofillRow.setOnAction(e -> autofillSelectedRow());
        extractAll.setOnAction(e -> runExtractAll(""));
        exportBtn.setOnAction(e -> exportXlsx());
        Button popCenter = new Button("⧉");
        popCenter.setOnAction(e -> popOut(centerPanel, "Extraction Sheet"));
        header.getChildren().addAll(title, spacer, copyMenu, pasteMenu, addRow, delRow, addCol, renameCol, delCol, autofillCell, autofillRow, extractAll, exportBtn, popCenter);

        table = new TableView<>(rows);
        table.setEditable(true);
        table.getSelectionModel().setSelectionMode(javafx.scene.control.SelectionMode.SINGLE);
        table.getSelectionModel().setCellSelectionEnabled(true);
        table.setFocusTraversable(true);
        table.setPlaceholder(new Label("Upload PDFs or click '+ Row' to add rows"));
        table.setFixedCellSize(25);
        rebuildTableColumns();
        // Start with empty rows so the sheet is always visible
        if (rows.isEmpty()) {
            for (int i = 0; i < 50; i++) addEmptyRow();
        }

        // Right-click context menu on table
        ContextMenu ctx = new ContextMenu();
        MenuItem ctxCopyCell = new MenuItem("Copy Cell");
        MenuItem ctxCopyRow = new MenuItem("Copy Row");
        MenuItem ctxCopyCol = new MenuItem("Copy Column");
        MenuItem ctxPasteCell = new MenuItem("Paste Cell");
        MenuItem ctxPasteDown = new MenuItem("Paste Down ↓");
        MenuItem ctxPasteRow = new MenuItem("Paste Row");
        MenuItem ctxPasteCol = new MenuItem("Paste Column");
        ctxCopyCell.setOnAction(e -> copyCell());
        ctxCopyRow.setOnAction(e -> copyRow());
        ctxCopyCol.setOnAction(e -> copyColumn());
        ctxPasteCell.setOnAction(e -> pasteCell());
        ctxPasteDown.setOnAction(e -> pasteDown());
        ctxPasteRow.setOnAction(e -> pasteRow());
        ctxPasteCol.setOnAction(e -> pasteColumn());
        ctx.getItems().addAll(ctxCopyCell, ctxCopyRow, ctxCopyCol,
                new SeparatorMenuItem(), ctxPasteCell, ctxPasteDown, ctxPasteRow, ctxPasteCol);
        table.setContextMenu(ctx);

        // Auto-expand: when user selects the last few rows, add more
        table.getSelectionModel().selectedIndexProperty().addListener((obs, oldIdx, newIdx) -> {
            if (newIdx != null && newIdx.intValue() >= rows.size() - 2) {
                for (int i = 0; i < 10; i++) addEmptyRow();
            }
        });

        // Keyboard shortcuts
        table.setOnKeyPressed(e -> {
            if (e.isControlDown() || e.isMetaDown()) {
                if (e.getCode() == javafx.scene.input.KeyCode.C) { copyCell(); e.consume(); }
                if (e.getCode() == javafx.scene.input.KeyCode.V) { pasteCell(); e.consume(); }
            }
        });

        Label hint = new Label("Click a cell to select. Right-click for copy/paste. Ctrl+C / Ctrl+V for cell.");
        hint.setPadding(new Insets(6, 10, 6, 10));
        hint.setStyle("-fx-background-color: #fafafa; -fx-text-fill: #777; -fx-font-size: 11;");

        root.setTop(header);
        root.setCenter(table);
        root.setBottom(hint);
        return root;
    }

    @SuppressWarnings({"unchecked","rawtypes"})
    void rebuildTableColumns() {
        table.getColumns().clear();

        TableColumn<Map<String, String>, String> fileCol = new TableColumn<>("Source File");
        fileCol.setCellValueFactory(cd -> {
            String v = cd.getValue() != null ? cd.getValue().getOrDefault("_filename", "") : "";
            return new SimpleStringProperty(v != null ? v : "");
        });
        fileCol.setCellFactory(column -> new AlwaysEditableCell("_filename"));
        fileCol.setPrefWidth(160);
        fileCol.setEditable(true);
        table.getColumns().add(fileCol);

        for (String c : columns) {
            final String col = c;
            TableColumn<Map<String, String>, String> tc = new TableColumn<>(col);
            tc.setCellValueFactory(cd -> {
                String v = cd.getValue() != null ? cd.getValue().getOrDefault(col, "") : "";
                return new SimpleStringProperty(v != null ? v : "");
            });
            tc.setCellFactory(column -> new AlwaysEditableCell(col));
            tc.setPrefWidth(140);
            tc.setEditable(true);
            table.getColumns().add(tc);
        }
    }


    // ---------- RIGHT: Chat (tabbed, multi-session) ----------
    BorderPane buildRight() {
        BorderPane root = new BorderPane();
        HBox header = new HBox(6);
        header.setPadding(new Insets(6));
        header.setAlignment(Pos.CENTER_LEFT);
        header.setStyle("-fx-background-color: #f5f5f7; -fx-border-color: #ddd; -fx-border-width: 0 0 1 0;");
        Label title = new Label("Chat");
        title.setStyle("-fx-font-weight: bold;");
        Region sp1 = new Region(); HBox.setHgrow(sp1, Priority.ALWAYS);
        Button newChat = new Button("+ New Chat");
        newChat.setOnAction(e -> addChatTab());
        Button popRight = new Button("⧉");
        popRight.setOnAction(e -> popOut(rightPanel, "Chat"));
        header.getChildren().addAll(title, sp1, newChat, popRight);

        chatTabs = new TabPane();
        chatTabs.setTabClosingPolicy(TabPane.TabClosingPolicy.ALL_TABS);
        addChatTab();

        root.setTop(header);
        root.setCenter(chatTabs);
        return root;
    }

    Tab addChatTab() {
        ChatSession s = new ChatSession("Chat " + chatCounter++);
        Tab tab = new Tab(s.title);
        tab.setUserData(s);

        Button send = new Button("Send");
        send.setStyle("-fx-base: #2563eb;");
        send.setOnAction(e -> sendChat(s));
        Button clearCtx = new Button("Clear Context");
        clearCtx.setStyle("-fx-text-fill: #dc2626;");
        clearCtx.setOnAction(e -> {
            s.clearContext();
            appendChatTo(s, "system", "Context cleared. Model has been reset.");
        });
        s.input.setOnKeyPressed(e -> {
            if (e.getCode() == javafx.scene.input.KeyCode.ENTER &&
                (e.isControlDown() || e.isMetaDown())) { sendChat(s); e.consume(); }
        });

        VBox buttons = new VBox(4, send, clearCtx);
        buttons.setAlignment(Pos.CENTER);

        HBox contextBar = new HBox(s.contextLabel);
        contextBar.setPadding(new Insets(2, 6, 2, 6));
        contextBar.setStyle("-fx-background-color: #f0f0f0; -fx-border-color: #ddd; -fx-border-width: 1 0 0 0;");

        BorderPane inputRow = new BorderPane();
        inputRow.setCenter(s.input);
        inputRow.setRight(buttons);
        BorderPane.setMargin(buttons, new Insets(0, 0, 0, 6));

        VBox bottom = new VBox();
        bottom.getChildren().addAll(contextBar, inputRow);
        bottom.setPadding(new Insets(6));
        bottom.setStyle("-fx-background-color: #fafafa; -fx-border-color: #eee; -fx-border-width: 1 0 0 0;");

        BorderPane content = new BorderPane();
        content.setCenter(s.log);
        content.setBottom(bottom);
        tab.setContent(content);
        s.updateContextDisplay();

        chatTabs.getTabs().add(tab);
        chatTabs.getSelectionModel().select(tab);
        return tab;
    }

    ChatSession currentSession() {
        if (chatTabs == null || chatTabs.getSelectionModel().getSelectedItem() == null) return null;
        return (ChatSession) chatTabs.getSelectionModel().getSelectedItem().getUserData();
    }

    // ---------- Working directory ----------
    /** Saved working directory path file (in project root). */
    static final Path WORKDIR_FILE = Paths.get(".pdf_workdir");

    void loadWorkingDir() {
        try {
            if (Files.exists(WORKDIR_FILE)) {
                String saved = Files.readString(WORKDIR_FILE).trim();
                if (!saved.isEmpty() && Files.isDirectory(Paths.get(saved))) {
                    WORKING_DIR = saved;
                    updateWorkingDirLabel();
                }
            }
        } catch (IOException ignored) {}
    }

    void saveWorkingDir(String dir) {
        try { Files.writeString(WORKDIR_FILE, dir); } catch (IOException ignored) {}
    }

    void updateWorkingDirLabel() {
        if (workingDirLabel == null) return;
        if (WORKING_DIR == null || WORKING_DIR.isEmpty()) {
            workingDirLabel.setText("");
        } else {
            String shown = WORKING_DIR.length() > 40
                    ? "…" + WORKING_DIR.substring(WORKING_DIR.length() - 37)
                    : WORKING_DIR;
            workingDirLabel.setText("📁 " + shown);
            workingDirLabel.setTooltip(new Tooltip(WORKING_DIR));
        }
    }

    void onLoadFolder() {
        javafx.stage.DirectoryChooser dc = new javafx.stage.DirectoryChooser();
        dc.setTitle("Pick a folder containing PDFs");
        if (WORKING_DIR != null && !WORKING_DIR.isEmpty()) {
            File d = new File(WORKING_DIR);
            if (d.isDirectory()) dc.setInitialDirectory(d);
        }
        File picked = dc.showDialog(null);
        if (picked == null) return;
        WORKING_DIR = picked.getAbsolutePath();
        saveWorkingDir(WORKING_DIR);
        updateWorkingDirLabel();

        // Find .pdf files (top-level only — keep it predictable)
        File[] files = picked.listFiles((d, n) -> n.toLowerCase().endsWith(".pdf"));
        if (files == null || files.length == 0) {
            alert("No PDFs found in " + picked.getName());
            return;
        }
        appendChat("system", "Loading " + files.length + " PDFs from " + picked.getAbsolutePath() + "…");
        for (File f : files) loadPdfFile(f, false);
        if (activePdf == null && !pdfs.isEmpty()) pdfListView.getSelectionModel().selectFirst();
    }

    // ---------- Upload ----------
    void onUpload() {
        FileChooser fc = new FileChooser();
        fc.setTitle("Select PDFs");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("PDF", "*.pdf"));
        if (WORKING_DIR != null && !WORKING_DIR.isEmpty()) {
            File d = new File(WORKING_DIR);
            if (d.isDirectory()) fc.setInitialDirectory(d);
        }
        List<File> files = fc.showOpenMultipleDialog(null);
        if (files == null) return;
        // Remember the folder of the first file as the working directory
        if (!files.isEmpty()) {
            String parent = files.get(0).getParent();
            if (parent != null) {
                WORKING_DIR = parent;
                saveWorkingDir(WORKING_DIR);
                updateWorkingDirLabel();
            }
        }
        Path up = Paths.get("uploads");
        try { Files.createDirectories(up); } catch (IOException ignored) {}
        Path up = Paths.get("uploads");
        try { Files.createDirectories(up); } catch (IOException ignored) {}

        for (File f : files) loadPdfFile(f, true);
        if (activePdf == null && !pdfs.isEmpty()) {
            pdfListView.getSelectionModel().selectFirst();
        }
    }

    /** Load a single PDF. If copyToUploads, the file is duplicated into uploads/. Otherwise used in place. */
    void loadPdfFile(File f, boolean copyToUploads) {
        // Skip duplicates
        for (PdfEntry existing : pdfs) {
            if (existing.path.toAbsolutePath().equals(f.toPath().toAbsolutePath())) {
                return;
            }
            if (!copyToUploads && existing.filename.equals(f.getName())) {
                return; // already loaded from same folder
            }
        }
        try {
            String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            Path pdfPath;
            if (copyToUploads) {
                Path up = Paths.get("uploads");
                Files.createDirectories(up);
                pdfPath = up.resolve(id + "_" + f.getName());
                Files.copy(f.toPath(), pdfPath, StandardCopyOption.REPLACE_EXISTING);
            } else {
                pdfPath = f.toPath();
            }
            PDDocument doc = Loader.loadPDF(pdfPath.toFile());
            String text = extractAllText(doc);
            PdfEntry pe = new PdfEntry(id, f.getName(), pdfPath, doc, text);
            pdfs.add(pe);
            // Try to reuse an empty row first
            Map<String, String> row = null;
            for (Map<String, String> r : rows) {
                if (r.get("_pdf_id") == null || r.get("_pdf_id").isEmpty()) {
                    row = r;
                    break;
                }
            }
            if (row == null) {
                row = new LinkedHashMap<>();
                for (String c : columns) row.put(c, "");
                rows.add(row);
            }
            row.put("_pdf_id", id);
            row.put("_filename", f.getName());
        } catch (Exception ex) {
            appendChat("system", "Failed to load " + f.getName() + ": " + ex.getMessage());
        }
    }

    String extractAllText(PDDocument doc) throws IOException {
        PDFTextStripper s = new PDFTextStripper();
        StringBuilder sb = new StringBuilder();
        int n = doc.getNumberOfPages();
        for (int i = 1; i <= n; i++) {
            s.setStartPage(i); s.setEndPage(i);
            sb.append("\n\n===== PAGE ").append(i).append(" =====\n").append(s.getText(doc));
        }
        return sb.toString();
    }

    // ---------- PDF rendering + drag selection ----------
    void selectPdf(PdfEntry pe) {
        activePdf = pe;
        currentPage = 0;
        renderCurrentPage();
        pdfListView.refresh(); // update active highlight
    }

    void gotoPage(int idx) {
        if (activePdf == null) return;
        if (idx < 0 || idx >= activePdf.doc.getNumberOfPages()) return;
        currentPage = idx;
        renderCurrentPage();
    }

    void renderCurrentPage() {
        if (activePdf == null) return;
        try {
            PDFRenderer r = new PDFRenderer(activePdf.doc);
            BufferedImage bi = r.renderImage(currentPage, RENDER_SCALE);
            WritableImage fx = SwingFXUtils.toFXImage(bi, null);
            pageView.setImage(fx);
            pageOverlay.setPrefSize(fx.getWidth(), fx.getHeight());
            pageOverlay.setMinSize(fx.getWidth(), fx.getHeight());
            pageOverlay.setMaxSize(fx.getWidth(), fx.getHeight());
            pageOverlay.getChildren().clear();
            pageInfo.setText((currentPage + 1) + " / " + activePdf.doc.getNumberOfPages());
            lastSelectedText = "";

            // Collect word positions for the current page
            currentPageWords.clear();
            try {
                WordCollector wc = new WordCollector();
                wc.setStartPage(currentPage + 1);
                wc.setEndPage(currentPage + 1);
                wc.writeText(activePdf.doc, new StringWriter());
                currentPageWords.addAll(wc.words);
            } catch (Exception ex) {
                // text positions unavailable; rectangle-only fall-back still works
            }
        } catch (IOException e) {
            appendChat("system", "Render error: " + e.getMessage());
        }
    }

    void wireDragSelect() {
        final double[] start = new double[2];
        final List<Rectangle> transientBoxes = new ArrayList<>();
        final Rectangle[] liveRect = { null };  // visible selection rectangle during drag
        final boolean[] dragging = { false };

        pageOverlay.setOnMousePressed(e -> {
            if (e.getButton() != MouseButton.PRIMARY || activePdf == null) return;
            start[0] = e.getX(); start[1] = e.getY();
            dragging[0] = true;
            transientBoxes.clear();
            // Remove any previous persistent selection rect
            pageOverlay.getChildren().removeIf(n -> n instanceof Rectangle &&
                    "selectionRect".equals(((Rectangle) n).getUserData()));
            // Start a new selection rectangle
            liveRect[0] = new Rectangle(start[0], start[1], 0, 0);
            liveRect[0].setFill(Color.rgb(37, 99, 235, 0.15));
            liveRect[0].setStroke(Color.web("#2563eb"));
            liveRect[0].setStrokeWidth(2);
            liveRect[0].getStrokeDashArray().addAll(6.0, 4.0);
            liveRect[0].setMouseTransparent(true);
            liveRect[0].setUserData("selectionRect");
            pageOverlay.getChildren().add(liveRect[0]);
        });
        pageOverlay.setOnMouseDragged(e -> {
            if (!dragging[0]) return;
            double x = Math.min(start[0], e.getX());
            double y = Math.min(start[1], e.getY());
            double w = Math.abs(e.getX() - start[0]);
            double h = Math.abs(e.getY() - start[1]);
            // Update the live selection rectangle
            if (liveRect[0] != null) {
                liveRect[0].setX(x); liveRect[0].setY(y);
                liveRect[0].setWidth(w); liveRect[0].setHeight(h);
            }
            // clear previous transient word highlights
            pageOverlay.getChildren().removeAll(transientBoxes);
            transientBoxes.clear();
            for (Word word : currentPageWords) {
                double wx = word.x * RENDER_SCALE;
                double wy = word.y * RENDER_SCALE;
                double ww = word.w * RENDER_SCALE;
                double wh = word.h * RENDER_SCALE;
                if (wx + ww >= x && wx <= x + w && wy + wh >= y && wy <= y + h) {
                    Rectangle r = new Rectangle(wx, wy, ww, wh);
                    r.setFill(Color.rgb(255, 230, 0, 0.45));
                    r.setStroke(null);
                    r.setMouseTransparent(true);
                    transientBoxes.add(r);
                }
            }
            pageOverlay.getChildren().addAll(transientBoxes);
        });
        pageOverlay.setOnMouseReleased(e -> {
            if (!dragging[0] || activePdf == null) { dragging[0] = false; return; }
            dragging[0] = false;
            double x = Math.min(start[0], e.getX());
            double y = Math.min(start[1], e.getY());
            double w = Math.abs(e.getX() - start[0]);
            double h = Math.abs(e.getY() - start[1]);
            if (w < 3 && h < 3) { // treat as a click — dismiss transient + live rect
                pageOverlay.getChildren().removeAll(transientBoxes);
                transientBoxes.clear();
                if (liveRect[0] != null) pageOverlay.getChildren().remove(liveRect[0]);
                liveRect[0] = null;
                lastDragRect = null;
                return;
            }
            // Collect words within drag rect and build reading-order text
            List<Word> matched = new ArrayList<>();
            for (Word word : currentPageWords) {
                double wx = word.x * RENDER_SCALE;
                double wy = word.y * RENDER_SCALE;
                double ww = word.w * RENDER_SCALE;
                double wh = word.h * RENDER_SCALE;
                if (wx + ww >= x && wx <= x + w && wy + wh >= y && wy <= y + h) {
                    matched.add(word);
                }
            }
            matched.sort((a, b) -> {
                if (Math.abs(a.y - b.y) > Math.min(a.h, b.h) * 0.5f) return Float.compare(a.y, b.y);
                return Float.compare(a.x, b.x);
            });
            StringBuilder sb = new StringBuilder();
            for (Word word : matched) {
                if (sb.length() > 0) sb.append(" ");
                sb.append(word.text);
            }
            lastSelectedText = sb.toString();
            lastDragRect = new double[] { x, y, w, h };

            // Highlights persist — if nothing matched (image-only page), fall back to region extract
            if (matched.isEmpty()) {
                try {
                    PDFTextStripperByArea s = new PDFTextStripperByArea();
                    float px = (float) (x / RENDER_SCALE);
                    float py = (float) (y / RENDER_SCALE);
                    float pw = (float) (w / RENDER_SCALE);
                    float ph = (float) (h / RENDER_SCALE);
                    s.addRegion("sel", new Rectangle2D.Float(px, py, pw, ph));
                    s.extractRegions(activePdf.doc.getPage(currentPage));
                    String text = s.getTextForRegion("sel");
                    lastSelectedText = text == null ? "" : text.trim().replaceAll("\\s+", " ");
                    if (!lastSelectedText.isEmpty()) {
                        Rectangle r = new Rectangle(x, y, w, h);
                        r.setFill(Color.rgb(255, 230, 0, 0.35));
                        r.setStroke(Color.rgb(200, 180, 0, 0.6));
                        r.setMouseTransparent(true);
                        pageOverlay.getChildren().add(r);
                    }
                } catch (Exception ignored) {}
            }
            transientBoxes.clear();
        });
    }

    void sendSelectionToCell() {
        if (lastSelectedText.isEmpty()) { alert("Drag a rectangle over text in the PDF first."); return; }
        Map<String, String> row = table.getSelectionModel().getSelectedItem();
        TablePosition<?, ?> pos = table.getFocusModel().getFocusedCell();
        if (row == null || pos == null || pos.getColumn() < 1) {
            alert("Click a cell in the spreadsheet first (not the Source File column).");
            return;
        }
        String colName = table.getColumns().get(pos.getColumn()).getText();
        String existing = row.getOrDefault(colName, "");
        String merged = existing.isEmpty() ? lastSelectedText : existing + " " + lastSelectedText;
        row.put(colName, merged);
        table.refresh();
    }

    // ---------- Columns ----------
    void addEmptyRow() {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("_pdf_id", "");
        row.put("_filename", "");
        for (String c : columns) row.put(c, "");
        rows.add(row);
    }

    void deleteSelectedRow() {
        Map<String, String> row = table.getSelectionModel().getSelectedItem();
        if (row == null) { alert("Select a row first."); return; }
        Alert a = new Alert(Alert.AlertType.CONFIRMATION, "Delete this row?");
        a.showAndWait().ifPresent(bt -> {
            if (bt == ButtonType.OK) rows.remove(row);
        });
    }

    void addColumnPrompt() {
        TextInputDialog d = new TextInputDialog();
        d.setHeaderText("New column name:");
        d.showAndWait().ifPresent(name -> {
            name = name.trim();
            if (name.isEmpty() || columns.contains(name)) return;
            columns.add(name);
            for (Map<String, String> r : rows) r.putIfAbsent(name, "");
            rebuildTableColumns();
        });
    }

    void renameColumnPrompt() {
        ChoiceDialog<String> cd = new ChoiceDialog<>(columns.isEmpty() ? null : columns.get(0), columns);
        cd.setHeaderText("Pick a column to rename:");
        cd.showAndWait().ifPresent(oldName -> {
            TextInputDialog t = new TextInputDialog(oldName);
            t.setHeaderText("New name for \"" + oldName + "\":");
            t.showAndWait().ifPresent(newName -> {
                newName = newName.trim();
                if (newName.isEmpty() || newName.equals(oldName)) return;
                int idx = columns.indexOf(oldName);
                columns.set(idx, newName);
                for (Map<String, String> r : rows) {
                    r.put(newName, r.getOrDefault(oldName, ""));
                    r.remove(oldName);
                }
                rebuildTableColumns();
            });
        });
    }

    void deleteColumnPrompt() {
        ChoiceDialog<String> cd = new ChoiceDialog<>(columns.isEmpty() ? null : columns.get(0), columns);
        cd.setHeaderText("Pick a column to delete:");
        cd.showAndWait().ifPresent(name -> {
            Alert a = new Alert(Alert.AlertType.CONFIRMATION, "Delete column \"" + name + "\"?");
            a.showAndWait().ifPresent(bt -> {
                if (bt == ButtonType.OK) {
                    columns.remove(name);
                    for (Map<String, String> r : rows) r.remove(name);
                    rebuildTableColumns();
                }
            });
        });
    }

    // ---------- Copy / Paste ----------
    private String getSelectedColName() {
        TablePosition<?, ?> pos = table.getFocusModel().getFocusedCell();
        if (pos == null || pos.getColumn() < 1) return null;
        return table.getColumns().get(pos.getColumn()).getText();
    }

    void copyCell() {
        Map<String, String> row = table.getSelectionModel().getSelectedItem();
        String col = getSelectedColName();
        if (row == null || col == null) { alert("Select a cell first."); return; }
        clipMode = ClipMode.CELL;
        clipCellValue = row.getOrDefault(col, "");
        // Also put on system clipboard
        javafx.scene.input.Clipboard cb = javafx.scene.input.Clipboard.getSystemClipboard();
        javafx.scene.input.ClipboardContent cc = new javafx.scene.input.ClipboardContent();
        cc.putString(clipCellValue);
        cb.setContent(cc);
        appendChat("system", "Copied cell \"" + col + "\": " +
                (clipCellValue.length() > 60 ? clipCellValue.substring(0, 60) + "…" : clipCellValue));
    }

    void copyRow() {
        Map<String, String> row = table.getSelectionModel().getSelectedItem();
        if (row == null) { alert("Select a row first."); return; }
        clipMode = ClipMode.ROW;
        clipRowData = new LinkedHashMap<>();
        for (String c : columns) clipRowData.put(c, row.getOrDefault(c, ""));
        appendChat("system", "Copied row: " + row.getOrDefault("_filename", "(unknown)"));
    }

    void copyColumn() {
        String col = getSelectedColName();
        if (col == null) { alert("Select a cell in the column to copy."); return; }
        clipMode = ClipMode.COLUMN;
        clipColumnName = col;
        clipColumnData = new LinkedHashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            clipColumnData.put(i, rows.get(i).getOrDefault(col, ""));
        }
        appendChat("system", "Copied column \"" + col + "\" (" + rows.size() + " values)");
    }

    void pasteCell() {
        Map<String, String> row = table.getSelectionModel().getSelectedItem();
        String col = getSelectedColName();
        if (row == null || col == null) { alert("Select a target cell first."); return; }
        // Prefer internal clipboard, fall back to system clipboard
        String value = null;
        if (clipMode == ClipMode.CELL && clipCellValue != null) {
            value = clipCellValue;
        } else {
            javafx.scene.input.Clipboard cb = javafx.scene.input.Clipboard.getSystemClipboard();
            if (cb.hasString()) value = cb.getString();
        }
        if (value == null || value.isEmpty()) { alert("Nothing to paste."); return; }
        row.put(col, value);
        table.refresh();
    }

    void pasteDown() {
        Map<String, String> row = table.getSelectionModel().getSelectedItem();
        String col = getSelectedColName();
        if (row == null || col == null) { alert("Select a target cell first."); return; }
        String value = null;
        if (clipMode == ClipMode.CELL && clipCellValue != null) {
            value = clipCellValue;
        } else {
            javafx.scene.input.Clipboard cb = javafx.scene.input.Clipboard.getSystemClipboard();
            if (cb.hasString()) value = cb.getString();
        }
        if (value == null || value.isEmpty()) { alert("Copy a cell first."); return; }
        int startIdx = rows.indexOf(row);
        if (startIdx < 0) return;
        int count = 0;
        for (int i = startIdx; i < rows.size(); i++) {
            rows.get(i).put(col, value);
            count++;
        }
        table.refresh();
        appendChat("system", "Pasted down \"" + col + "\" into " + count + " cells");
    }

    void pasteRow() {
        Map<String, String> row = table.getSelectionModel().getSelectedItem();
        if (row == null) { alert("Select a target row first."); return; }
        if (clipMode != ClipMode.ROW || clipRowData == null) { alert("Copy a row first."); return; }
        for (String c : columns) {
            String v = clipRowData.get(c);
            if (v != null) row.put(c, v);
        }
        table.refresh();
        appendChat("system", "Pasted row into: " + row.getOrDefault("_filename", "(unknown)"));
    }

    void pasteColumn() {
        String col = getSelectedColName();
        if (col == null) { alert("Select a cell in the target column."); return; }
        if (clipMode != ClipMode.COLUMN || clipColumnData == null) { alert("Copy a column first."); return; }
        for (Map.Entry<Integer, String> e : clipColumnData.entrySet()) {
            int idx = e.getKey();
            if (idx < rows.size()) {
                rows.get(idx).put(col, e.getValue());
            }
        }
        table.refresh();
        appendChat("system", "Pasted column \"" + clipColumnName + "\" → \"" + col + "\"");
    }

    /** Cell that is ALWAYS a TextField — click and type, no double-click needed. */
    @SuppressWarnings("unchecked")
    class AlwaysEditableCell extends TableCell<Map<String, String>, String> {
        private final TextField textField = new TextField();
        private final String colName;
        private boolean updating = false;

        AlwaysEditableCell(String colName) {
            this.colName = colName;
            textField.setStyle("-fx-background-color: transparent; -fx-border-color: transparent; " +
                    "-fx-padding: 0 4; -fx-font-size: 12;");
            textField.textProperty().addListener((obs, oldVal, newVal) -> {
                if (updating) return;
                if (getTableRow() != null && getTableRow().getItem() != null) {
                    Map<String, String> row = (Map<String, String>) getTableRow().getItem();
                    row.put(colName, newVal);
                }
            });
            textField.focusedProperty().addListener((obs, wasFocused, isFocused) -> {
                if (isFocused && getTableRow() != null) {
                    table.getSelectionModel().clearSelection();
                    table.getSelectionModel().select(getIndex(), getTableColumn());
                    table.getFocusModel().focus(getIndex(), getTableColumn());
                }
            });
            setGraphic(textField);
            setContentDisplay(javafx.scene.control.ContentDisplay.GRAPHIC_ONLY);
        }

        @Override
        protected void updateItem(String item, boolean empty) {
            super.updateItem(item, empty);
            if (empty || getTableRow() == null || getTableRow().getItem() == null) {
                setGraphic(null);
            } else {
                updating = true;
                textField.setText(item == null ? "" : item);
                updating = false;
                setGraphic(textField);
            }
        }
    }

    // ---------- Send current page to model ----------
    void sendCurrentPageToModel() {
        if (activePdf == null) { alert("Select a PDF first."); return; }
        ChatSession cs = currentSession();
        if (cs == null) { alert("Open a chat tab first."); return; }

        int pageNum = currentPage; // 0-indexed
        PdfEntry pe = activePdf;
        appendChatTo(cs, "system", "Sending page " + (pageNum + 1) + " of " +
                pe.filename + " to model…");

        Task<Void> task = new Task<>() {
            @Override protected Void call() throws Exception {
                // Extract text for just this page
                PDFTextStripper stripper = new PDFTextStripper();
                stripper.setStartPage(pageNum + 1);
                stripper.setEndPage(pageNum + 1);
                String pageText = stripper.getText(pe.doc);

                // Also check if Marker text has this page
                String markerNote = "";
                if (pe.markerText != null && !pe.markerText.isBlank()) {
                    markerNote = "\n\n[Marker-processed full document text is also available " +
                            "for context — tables are in pipe-syntax.]\n" +
                            pe.markerText.substring(0, Math.min(pe.markerText.length(), 40_000));
                }

                // Render page image
                List<String> imgs = renderPageRange(pe, pageNum, pageNum + 1);

                String sys = "You are an assistant helping with a systematic literature review. " +
                        "The user has sent you a specific page from a research paper. " +
                        "You receive both the rendered page image AND the extracted text. " +
                        "Use the image to read any tables, figures, or charts accurately. " +
                        "Answer any questions the user asks about this page. " +
                        "If the user hasn't asked a question yet, describe what you see on this page — " +
                        "key content, any tables with their data, figures, and notable findings.";

                String userText = "Page " + (pageNum + 1) + " of \"" + pe.filename + "\"\n\n" +
                        "Extracted text:\n" + pageText + markerNote;

                String reply = callOpenAIVision(sys, userText, imgs, false);

                Platform.runLater(() -> {
                    appendChatTo(cs, "assistant", reply);
                    cs.history.add(Map.of("role", "user", "content",
                            "[Sent page " + (pageNum + 1) + " of " + pe.filename + "]"));
                    cs.history.add(Map.of("role", "assistant", "content", reply));
                });
                return null;
            }
        };
        task.setOnFailed(e -> appendChatTo(cs, "system",
                "Page send error: " + task.getException().getMessage()));
        Thread t = new Thread(task, "send-page");
        t.setDaemon(true);
        t.start();
    }

    // ---------- Marker integration ----------
    void runMarkerOnActive() {
        if (activePdf == null) { alert("Select a PDF first."); return; }
        if ("done".equals(activePdf.markerStatus)) {
            appendChat("system", "Marker: Already complete for " + activePdf.filename + ".");
            return;
        }
        if ("running".equals(activePdf.markerStatus)) {
            appendChat("system", "Marker: Already running for " + activePdf.filename + ". Please wait.");
            return;
        }
        runMarkerAsync(activePdf);
    }

    void runMarkerAsync(PdfEntry pe) {
        if (!MARKER_ENABLED) { pe.markerStatus = "skipped"; return; }
        pe.markerStatus = "running";
        appendChat("system", "Marker: processing " + pe.filename + "…");
        Task<Void> task = new Task<>() {
            @Override protected Void call() {
                try {
                    Path outDir = Paths.get("marker_out", pe.id);
                    Files.createDirectories(outDir);
                    ProcessBuilder pb = new ProcessBuilder(
                            MARKER_CMD, pe.path.toAbsolutePath().toString(),
                            "--output_dir", outDir.toAbsolutePath().toString());
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    activeProcesses.add(p);
                    StringBuilder log = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                        String line;
                        while ((line = br.readLine()) != null) log.append(line).append('\n');
                    }
                    int exit = p.waitFor();
                    activeProcesses.remove(p);
                    if (exit != 0) {
                        pe.markerStatus = "failed";
                        Platform.runLater(() -> {
                            appendChat("system",
                                "Marker: Failed (exit " + exit + ") for " + pe.filename +
                                ". Falling back to PDFBox text.");
                            pdfListView.refresh();
                        });
                        return null;
                    }
                    // Find the .md file marker produced (recursive search)
                    Path md = findMarkdown(outDir);
                    if (md == null) {
                        pe.markerStatus = "failed";
                        Platform.runLater(() -> appendChat("system",
                                "Marker: Failed — no output produced for " + pe.filename + ". Falling back to PDFBox text."));
                        return null;
                    }
                    pe.markerText = Files.readString(md);
                    pe.markerStatus = "done";
                    Platform.runLater(() -> {
                        appendChat("system",
                            "Marker: Complete — " + pe.filename + " (" + pe.markerText.length() + " chars extracted)");
                        pdfListView.refresh();
                    });
                } catch (Exception ex) {
                    pe.markerStatus = "failed";
                    Platform.runLater(() -> {
                        appendChat("system",
                            "Marker: Failed for " + pe.filename + " — " + ex.getMessage() +
                            ". Is `" + MARKER_CMD + "` on your PATH?");
                        pdfListView.refresh();
                    });
                }
                return null;
            }
        };
        Thread t = new Thread(task, "marker-" + pe.id);
        t.setDaemon(true);
        t.start();
    }

    // ---------- View extracted tables ----------
    void showExtractedTables() {
        if (activePdf == null) { alert("Select a PDF first."); return; }
        if (activePdf.tatrTablesJson == null || activePdf.tatrTablesJson.size() == 0) {
            alert("No tables found. Run 'Use Table Transformer' first (or it returned no tables).");
            return;
        }
        Stage stage = new Stage();
        stage.setTitle("Extracted Tables — " + activePdf.filename);

        VBox content = new VBox(14);
        content.setPadding(new Insets(10));

        JsonNode tables = activePdf.tatrTablesJson;
        for (int i = 0; i < tables.size(); i++) {
            JsonNode t = tables.get(i);
            int page = t.get("page").asInt();
            JsonNode rows = t.get("rows");
            if (rows == null || rows.size() == 0) continue;

            Label header = new Label("Table " + (i + 1) + " — Page " + page +
                    "  (" + rows.size() + " rows × " + rows.get(0).size() + " cols)");
            header.setStyle("-fx-font-weight: bold; -fx-font-size: 13;");

            Button copyBtn = new Button("Copy as TSV");
            final int idx = i;
            copyBtn.setOnAction(e -> {
                StringBuilder sb = new StringBuilder();
                for (JsonNode row : rows) {
                    for (int c = 0; c < row.size(); c++) {
                        if (c > 0) sb.append("\t");
                        sb.append(row.get(c).asText());
                    }
                    sb.append("\n");
                }
                javafx.scene.input.ClipboardContent cc = new javafx.scene.input.ClipboardContent();
                cc.putString(sb.toString());
                javafx.scene.input.Clipboard.getSystemClipboard().setContent(cc);
                appendChat("system", "Copied table " + (idx + 1) + " as TSV to clipboard");
            });

            Button deleteBtn = new Button("Delete");
            deleteBtn.setStyle("-fx-text-fill: #dc2626;");
            deleteBtn.setOnAction(e -> {
                Alert a = new Alert(Alert.AlertType.CONFIRMATION,
                        "Delete Table " + (idx + 1) + "? It will be removed from future LLM prompts.");
                a.showAndWait().ifPresent(bt -> {
                    if (bt == ButtonType.OK) {
                        deleteTatrTable(activePdf, idx);
                        stage.close();
                        showExtractedTables();
                    }
                });
            });

            HBox hdrBox = new HBox(10, header, copyBtn, deleteBtn);
            hdrBox.setAlignment(Pos.CENTER_LEFT);

            // Build a JavaFX TableView from the rows
            TableView<List<String>> tv = new TableView<>();
            tv.setEditable(false);
            int cols = rows.get(0).size();
            JsonNode headerRow = rows.get(0);
            for (int c = 0; c < cols; c++) {
                final int colIdx = c;
                String colName = headerRow.get(c).asText();
                if (colName.isEmpty()) colName = "Col " + (c + 1);
                TableColumn<List<String>, String> tc = new TableColumn<>(colName);
                tc.setCellValueFactory(cd -> new SimpleStringProperty(
                        colIdx < cd.getValue().size() ? cd.getValue().get(colIdx) : ""));
                tc.setPrefWidth(140);
                tv.getColumns().add(tc);
            }
            ObservableList<List<String>> items = FXCollections.observableArrayList();
            for (int r = 1; r < rows.size(); r++) {
                JsonNode row = rows.get(r);
                List<String> rowData = new ArrayList<>();
                for (JsonNode cell : row) rowData.add(cell.asText());
                items.add(rowData);
            }
            tv.setItems(items);
            tv.setFixedCellSize(28);
            // header ~30px + row height * count + scrollbar cushion
            double targetHeight = 35 + items.size() * 28 + 8;
            tv.setPrefHeight(Math.min(500, targetHeight));
            tv.setMinHeight(Math.min(500, targetHeight));

            content.getChildren().addAll(hdrBox, tv);
        }

        ScrollPane sp = new ScrollPane(content);
        sp.setFitToWidth(true);
        stage.setScene(new Scene(sp, 900, 700));
        stage.show();
    }

    /** Remove a table by index from the active PDF's TATR output. Regenerates the Markdown. */
    void deleteTatrTable(PdfEntry pe, int idx) {
        if (pe == null || !(pe.tatrTablesJson instanceof ArrayNode)) return;
        ArrayNode arr = (ArrayNode) pe.tatrTablesJson;
        if (idx < 0 || idx >= arr.size()) return;
        arr.remove(idx);

        // Rebuild the Markdown from the remaining tables
        StringBuilder md = new StringBuilder();
        for (int ti = 0; ti < arr.size(); ti++) {
            JsonNode t = arr.get(ti);
            int page = t.get("page").asInt();
            md.append("\n### Table ").append(ti + 1).append(" (page ").append(page).append(")\n");
            JsonNode rowsN = t.get("rows");
            if (rowsN == null || rowsN.size() == 0) continue;
            JsonNode header = rowsN.get(0);
            md.append("|");
            for (JsonNode c : header) md.append(" ").append(escapeMd(c.asText())).append(" |");
            md.append("\n|");
            for (int k = 0; k < header.size(); k++) md.append("---|");
            md.append("\n");
            for (int r = 1; r < rowsN.size(); r++) {
                JsonNode row = rowsN.get(r);
                md.append("|");
                for (JsonNode c : row) md.append(" ").append(escapeMd(c.asText())).append(" |");
                md.append("\n");
            }
        }
        pe.tatrTablesMd = md.toString();
        appendChat("system", "Deleted table — " + arr.size() + " tables remain for " + pe.filename);
    }

    // ---------- Stop / cancel ----------
    void stopAllRunning() {
        stopRequested = true;
        int procs = activeProcesses.size();
        int calls = activeCalls.size();
        // Kill subprocesses (Marker, TATR, DePlot)
        for (Process p : activeProcesses) {
            try { p.destroyForcibly(); } catch (Exception ignored) {}
        }
        activeProcesses.clear();
        // Cancel in-flight HTTP calls
        for (okhttp3.Call c : activeCalls) {
            try { c.cancel(); } catch (Exception ignored) {}
        }
        activeCalls.clear();
        appendChat("system", "STOP requested — killed " + procs + " subprocess(es) and " +
                calls + " in-flight API call(s). Running extraction loops will halt on next chunk.");
    }

    /** Reset stop flag — called at the start of user-initiated long operations. */
    void resetStopFlag() { stopRequested = false; }

    // ---------- DePlot (chart → data table) ----------
    void runDeplotOnActive() {
        if (activePdf == null) { alert("Select a PDF first."); return; }
        PdfEntry pe = activePdf;
        int pageIdx = currentPage;
        double[] rect = lastDragRect;
        appendChat("system", "DePlot: rendering " + (rect != null ? "selected region" : "full page") +
                " of page " + (pageIdx + 1) + " in " + pe.filename + "…");

        Task<Void> task = new Task<>() {
            @Override protected Void call() {
                try {
                    // Render page at 2x for better chart fidelity
                    PDFRenderer r = new PDFRenderer(pe.doc);
                    BufferedImage full = r.renderImage(pageIdx, 2.0f);
                    BufferedImage subject;
                    if (rect != null && rect[2] > 20 && rect[3] > 20) {
                        // Drag rect was captured at RENDER_SCALE; map to 2x render
                        double s = 2.0 / RENDER_SCALE;
                        int x = (int) Math.max(0, rect[0] * s);
                        int y = (int) Math.max(0, rect[1] * s);
                        int w = (int) Math.min(full.getWidth() - x, rect[2] * s);
                        int h = (int) Math.min(full.getHeight() - y, rect[3] * s);
                        subject = full.getSubimage(x, y, w, h);
                    } else {
                        subject = full;
                    }

                    Path outDir = Paths.get("marker_out", pe.id);
                    Files.createDirectories(outDir);
                    Path imgPath = outDir.resolve("deplot_chart.png").toAbsolutePath();
                    javax.imageio.ImageIO.write(subject, "png", imgPath.toFile());
                    Path outJson = outDir.resolve("deplot.json").toAbsolutePath();

                    Path scriptPath = Paths.get("scripts", "deplot_extract.py").toAbsolutePath();
                    if (!Files.exists(scriptPath)) {
                        Platform.runLater(() -> appendChat("system",
                                "DePlot: script not found at " + scriptPath));
                        return null;
                    }
                    ProcessBuilder pb = new ProcessBuilder(
                            TATR_PYTHON, scriptPath.toString(),
                            imgPath.toString(), outJson.toString());
                    Path modelsDir = Paths.get("models").toAbsolutePath();
                    Files.createDirectories(modelsDir);
                    pb.environment().put("HF_HOME", modelsDir.toString());
                    pb.environment().put("TRANSFORMERS_CACHE", modelsDir.toString());
                    pb.environment().put("HUGGINGFACE_HUB_CACHE", modelsDir.toString());
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    activeProcesses.add(p);
                    StringBuilder log = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                        String line;
                        while ((line = br.readLine()) != null) log.append(line).append('\n');
                    }
                    int exit = p.waitFor();
                    activeProcesses.remove(p);
                    if (exit != 0 || !Files.exists(outJson)) {
                        Platform.runLater(() -> {
                            appendChat("system", "DePlot: Failed (exit " + exit +
                                    "). Install: " + TATR_PYTHON + " -m pip install torch transformers pillow");
                            if (log.length() > 0) appendChat("system", "DePlot output: " +
                                    log.toString().substring(0, Math.min(600, log.length())));
                        });
                        return null;
                    }

                    JsonNode result = M.readTree(Files.readString(outJson));
                    if (result.has("error")) {
                        Platform.runLater(() -> appendChat("system",
                                "DePlot error: " + result.get("error").asText()));
                        return null;
                    }
                    Platform.runLater(() -> showDeplotResult(pe, pageIdx, result));
                } catch (Exception ex) {
                    Platform.runLater(() -> appendChat("system",
                            "DePlot: Failed — " + ex.getMessage()));
                }
                return null;
            }
        };
        Thread t = new Thread(task, "deplot");
        t.setDaemon(true);
        t.start();
    }

    void showDeplotResult(PdfEntry pe, int pageIdx, JsonNode result) {
        Stage stage = new Stage();
        stage.setTitle("DePlot — page " + (pageIdx + 1) + " of " + pe.filename);
        VBox content = new VBox(10);
        content.setPadding(new Insets(10));

        String title = result.has("title") ? result.get("title").asText() : "";
        if (!title.isBlank()) {
            Label t = new Label("Chart title: " + title);
            t.setStyle("-fx-font-weight: bold; -fx-font-size: 14;");
            content.getChildren().add(t);
        }

        JsonNode rows = result.get("rows");
        int cols = 0;
        if (rows != null && rows.size() > 0) cols = rows.get(0).size();

        TableView<List<String>> tv = new TableView<>();
        if (rows != null && rows.size() > 0) {
            JsonNode header = rows.get(0);
            for (int c = 0; c < cols; c++) {
                final int ci = c;
                String name = header.size() > c ? header.get(c).asText() : "Col " + (c + 1);
                TableColumn<List<String>, String> tc = new TableColumn<>(name.isEmpty() ? "Col " + (c + 1) : name);
                tc.setCellValueFactory(cd -> new SimpleStringProperty(
                        ci < cd.getValue().size() ? cd.getValue().get(ci) : ""));
                tc.setPrefWidth(140);
                tv.getColumns().add(tc);
            }
            ObservableList<List<String>> items = FXCollections.observableArrayList();
            for (int r = 1; r < rows.size(); r++) {
                List<String> rowData = new ArrayList<>();
                for (JsonNode cell : rows.get(r)) rowData.add(cell.asText());
                items.add(rowData);
            }
            tv.setItems(items);
            tv.setFixedCellSize(28);
            tv.setPrefHeight(Math.min(500, 35 + items.size() * 28 + 8));
        }

        Button copyTsv = new Button("Copy as TSV");
        copyTsv.setOnAction(e -> {
            StringBuilder sb = new StringBuilder();
            if (rows != null) for (JsonNode row : rows) {
                for (int c = 0; c < row.size(); c++) {
                    if (c > 0) sb.append("\t");
                    sb.append(row.get(c).asText());
                }
                sb.append("\n");
            }
            javafx.scene.input.ClipboardContent cc = new javafx.scene.input.ClipboardContent();
            cc.putString(sb.toString());
            javafx.scene.input.Clipboard.getSystemClipboard().setContent(cc);
            appendChat("system", "Copied DePlot table as TSV");
        });

        Label rawLabel = new Label("Raw DePlot output:");
        rawLabel.setStyle("-fx-font-size: 11; -fx-text-fill: #666;");
        TextArea raw = new TextArea(result.has("raw") ? result.get("raw").asText() : "");
        raw.setEditable(false);
        raw.setWrapText(true);
        raw.setPrefRowCount(6);

        content.getChildren().addAll(new HBox(10, copyTsv), tv, rawLabel, raw);
        ScrollPane sp = new ScrollPane(content);
        sp.setFitToWidth(true);
        stage.setScene(new Scene(sp, 800, 650));
        stage.show();
    }

    // ---------- Table Transformer (TATR) integration ----------
    void runTatrOnActive() {
        if (activePdf == null) { alert("Select a PDF first."); return; }
        if ("done".equals(activePdf.tatrStatus)) {
            appendChat("system", "Table Transformer: Already complete for " + activePdf.filename + ".");
            return;
        }
        if ("running".equals(activePdf.tatrStatus)) {
            appendChat("system", "Table Transformer: Already running for " + activePdf.filename + ".");
            return;
        }
        runTatrAsync(activePdf);
    }

    void runTatrAsync(PdfEntry pe) {
        if (!TATR_ENABLED) { pe.tatrStatus = "skipped"; return; }
        pe.tatrStatus = "running";
        appendChat("system", "Table Transformer: processing " + pe.filename +
                "… (first run downloads ~500 MB of model weights)");
        pdfListView.refresh();
        Task<Void> task = new Task<>() {
            @Override protected Void call() {
                try {
                    Path scriptPath = Paths.get("scripts", "tatr_extract.py").toAbsolutePath();
                    if (!Files.exists(scriptPath)) {
                        pe.tatrStatus = "failed";
                        Platform.runLater(() -> appendChat("system",
                                "TATR: script not found at " + scriptPath));
                        return null;
                    }
                    Path outJson = Paths.get("marker_out", pe.id, "tatr.json").toAbsolutePath();
                    Files.createDirectories(outJson.getParent());

                    ProcessBuilder pb = new ProcessBuilder(
                            TATR_PYTHON, scriptPath.toString(),
                            pe.path.toAbsolutePath().toString(),
                            outJson.toString());
                    Path modelsDir = Paths.get("models").toAbsolutePath();
                    Files.createDirectories(modelsDir);
                    pb.environment().put("HF_HOME", modelsDir.toString());
                    pb.environment().put("TRANSFORMERS_CACHE", modelsDir.toString());
                    pb.environment().put("HUGGINGFACE_HUB_CACHE", modelsDir.toString());
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    activeProcesses.add(p);
                    StringBuilder log = new StringBuilder();
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                        String line;
                        while ((line = br.readLine()) != null) log.append(line).append('\n');
                    }
                    int exit = p.waitFor();
                    activeProcesses.remove(p);
                    if (exit != 0 || !Files.exists(outJson)) {
                        pe.tatrStatus = "failed";
                        Platform.runLater(() -> {
                            appendChat("system", "TATR: Failed (exit " + exit + ") for " + pe.filename +
                                    ". Install with: " + TATR_PYTHON +
                                    " -m pip install torch transformers pymupdf pillow");
                            if (log.length() > 0) appendChat("system", "TATR output: " +
                                    log.toString().substring(0, Math.min(800, log.length())));
                            pdfListView.refresh();
                        });
                        return null;
                    }

                    JsonNode result = M.readTree(Files.readString(outJson));
                    if (result.has("error")) {
                        pe.tatrStatus = "failed";
                        Platform.runLater(() -> {
                            appendChat("system", "TATR error: " + result.get("error").asText());
                            pdfListView.refresh();
                        });
                        return null;
                    }
                    JsonNode tables = result.get("tables");
                    int tableCount = tables != null ? tables.size() : 0;
                    StringBuilder md = new StringBuilder();
                    if (tableCount > 0) {
                        for (int ti = 0; ti < tables.size(); ti++) {
                            JsonNode t = tables.get(ti);
                            int page = t.get("page").asInt();
                            md.append("\n### Table ").append(ti + 1).append(" (page ").append(page).append(")\n");
                            JsonNode rowsN = t.get("rows");
                            if (rowsN == null || rowsN.size() == 0) continue;
                            JsonNode header = rowsN.get(0);
                            md.append("|");
                            for (JsonNode c : header) md.append(" ").append(escapeMd(c.asText())).append(" |");
                            md.append("\n|");
                            for (int k = 0; k < header.size(); k++) md.append("---|");
                            md.append("\n");
                            for (int r = 1; r < rowsN.size(); r++) {
                                JsonNode row = rowsN.get(r);
                                md.append("|");
                                for (JsonNode c : row) md.append(" ").append(escapeMd(c.asText())).append(" |");
                                md.append("\n");
                            }
                        }
                    }
                    pe.tatrTablesMd = md.toString();
                    pe.tatrTablesJson = tables;
                    pe.tatrStatus = "done";
                    final int ft = tableCount;
                    Platform.runLater(() -> {
                        appendChat("system", "Table Transformer: Complete — " + pe.filename +
                                " (" + ft + " tables found)");
                        pdfListView.refresh();
                    });
                } catch (Exception ex) {
                    pe.tatrStatus = "failed";
                    Platform.runLater(() -> {
                        appendChat("system", "TATR: Failed — " + ex.getMessage() +
                                ". Check TATR_PYTHON in .env points to a python with torch+transformers+pymupdf installed.");
                        pdfListView.refresh();
                    });
                }
                return null;
            }
        };
        Thread t = new Thread(task, "tatr-" + pe.id);
        t.setDaemon(true);
        t.start();
    }

    private static String escapeMd(String s) {
        if (s == null) return "";
        return s.replace("|", "\\|").replace("\n", " ").trim();
    }

    Path findMarkdown(Path dir) throws IOException {
        if (!Files.exists(dir)) return null;
        try (var stream = Files.walk(dir)) {
            return stream.filter(p -> p.toString().toLowerCase().endsWith(".md"))
                         .findFirst().orElse(null);
        }
    }

    // ---------- Vision helpers ----------
    /** Render a specific range of pages to JPEG data URLs. */
    List<String> renderPageRange(PdfEntry pe, int fromPage, int toPageExcl) {
        List<String> out = new ArrayList<>();
        if (!VISION_ENABLED) return out;
        try {
            PDFRenderer r = new PDFRenderer(pe.doc);
            for (int i = fromPage; i < toPageExcl; i++) {
                BufferedImage bi = r.renderImage(i, VISION_SCALE);
                BufferedImage rgb = new BufferedImage(bi.getWidth(), bi.getHeight(), BufferedImage.TYPE_INT_RGB);
                rgb.createGraphics().drawImage(bi, 0, 0, java.awt.Color.WHITE, null);
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                javax.imageio.ImageIO.write(rgb, "jpg", baos);
                String b64 = Base64.getEncoder().encodeToString(baos.toByteArray());
                out.add("data:image/jpeg;base64," + b64);
            }
        } catch (Exception ex) {
            Platform.runLater(() -> appendChat("system",
                    "Vision render failed for " + pe.filename + " pages " + (fromPage+1) +
                    "-" + toPageExcl + ": " + ex.getMessage()));
        }
        return out;
    }

    /** Render all pages (up to VISION_MAX_PAGES) as data URLs — for single-shot calls only. */
    List<String> renderPagesAsDataUrls(PdfEntry pe) {
        int n = Math.min(pe.doc.getNumberOfPages(), VISION_MAX_PAGES);
        return renderPageRange(pe, 0, n);
    }

    /**
     * Chunked extraction: send VISION_CHUNK_SIZE pages at a time, each call extracts
     * columns for that chunk. Results are merged — later chunks fill empty values.
     * rowContext: existing values already in the row (subgroup, intervention, etc.)
     * that the model should CONSTRAIN its extraction to.
     */
    Map<String, String> chunkedExtract(PdfEntry pe, List<String> cols, String extraInstructions,
                                        Map<String, String> rowContext) throws IOException {
        int totalPages = Math.min(pe.doc.getNumberOfPages(), VISION_MAX_PAGES);
        String src = pe.bestText();
        String text = src.length() > 120_000 ? src.substring(0, 120_000) : src;
        StringBuilder fmt = new StringBuilder();
        boolean hasTatr = pe.tatrTablesMd != null && !pe.tatrTablesMd.isBlank();
        boolean hasMarker = pe.markerText != null && !pe.markerText.isBlank();
        if (hasTatr) {
            fmt.append("CRITICAL: The text begins with a '## Tables extracted by Table Transformer' section ")
               .append("containing the paper's tables as structured Markdown pipe-tables. ")
               .append("When the requested field appears in any of those tables, ALWAYS use the ")
               .append("table value as the source of truth — do not paraphrase or guess from narrative. ")
               .append("Quote the exact cell value. ");
        }
        if (hasMarker) {
            fmt.append("The body text is Marker-processed Markdown with tables in pipe-syntax and ")
               .append("equations in LaTeX. Prefer table rows over narrative text when both convey a number. ");
        }
        String fmtNote = fmt.toString();

        // Build row-context note: highlight subgroup/intervention/arm/cohort/group values
        StringBuilder ctxNote = new StringBuilder();
        if (rowContext != null && !rowContext.isEmpty()) {
            List<String> stratifyKeywords = List.of(
                "subgroup", "intervention", "arm", "group", "cohort",
                "treatment", "comparator", "population", "dose");
            StringBuilder stratBuf = new StringBuilder();
            StringBuilder otherBuf = new StringBuilder();
            for (Map.Entry<String, String> e : rowContext.entrySet()) {
                String k = e.getKey();
                String v = e.getValue();
                if (v == null || v.isBlank()) continue;
                if (k.startsWith("_")) continue; // skip internal fields
                String lk = k.toLowerCase();
                boolean isStrat = stratifyKeywords.stream().anyMatch(lk::contains);
                if (isStrat) {
                    stratBuf.append("  • ").append(k).append(" = \"").append(v).append("\"\n");
                } else {
                    otherBuf.append("  • ").append(k).append(" = \"").append(v).append("\"\n");
                }
            }
            if (stratBuf.length() > 0) {
                ctxNote.append("\n\n==========================================\n")
                       .append("ROW CONTEXT — READ CAREFULLY\n")
                       .append("==========================================\n")
                       .append("This row corresponds to a SINGLE ARM / SUBGROUP of the study.\n")
                       .append("The arm is identified by these LABELS (these are identifiers, NOT data):\n")
                       .append(stratBuf)
                       .append("\nHARD RULES:\n")
                       .append("1. The labels above are ROW IDENTIFIERS. DO NOT copy these label values ")
                       .append("into any OTHER column you are asked to extract. Every other column must ")
                       .append("contain a DIFFERENT value (a number, a name, an outcome, etc.) that is ")
                       .append("SPECIFIC to this arm.\n")
                       .append("2. If you are asked to extract 'Comparator' and the Intervention label is ")
                       .append("'Chemotherapy alone', the Comparator is whatever OTHER arm this study ")
                       .append("compared it against (e.g. 'Ivonescimab + chemotherapy') — NOT 'Chemotherapy alone' again.\n")
                       .append("3. Look in the paper for tables, forest plots, or subsections that report ")
                       .append("results BROKEN DOWN by the identified arm. Extract numbers/strings SPECIFIC ")
                       .append("to that arm.\n")
                       .append("4. If a column is truly not reported for this specific arm, return an empty string. ")
                       .append("Do NOT fall back to the overall-study value. Do NOT echo the arm label.\n")
                       .append("==========================================\n");
            }
            if (otherBuf.length() > 0) {
                ctxNote.append("\nOther fields already filled in this row (for reference — do NOT copy these values into new columns):\n")
                       .append(otherBuf);
            }
        }
        String rowCtxNote = ctxNote.toString();

        Map<String, String> merged = new LinkedHashMap<>();
        for (String c : cols) merged.put(c, "");

        int chunks = (int) Math.ceil((double) totalPages / VISION_CHUNK_SIZE);
        long lastCallMs = 0L;
        final long MIN_INTERVAL_MS = 4500L; // ~13 chunks/minute to stay under 200k TPM
        for (int chunk = 0; chunk < chunks; chunk++) {
            if (stopRequested) {
                Platform.runLater(() -> appendChat("system", "  Extraction stopped by user."));
                break;
            }
            // Throttle: don't fire chunks faster than the rate limit allows
            long elapsed = System.currentTimeMillis() - lastCallMs;
            if (lastCallMs > 0 && elapsed < MIN_INTERVAL_MS) {
                try { Thread.sleep(MIN_INTERVAL_MS - elapsed); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
            if (stopRequested) break;
            int from = chunk * VISION_CHUNK_SIZE;
            int to = Math.min(from + VISION_CHUNK_SIZE, totalPages);
            final int chunkNum = chunk + 1;

            Platform.runLater(() -> appendChat("system",
                    "  " + pe.filename + ": scanning pages " + (from+1) + "-" + to +
                    " (chunk " + chunkNum + "/" + chunks + ")"));

            List<String> imgs = renderPageRange(pe, from, to);

            // Only send unfilled columns to reduce token usage
            List<String> remaining = new ArrayList<>();
            for (String c : cols) if (merged.get(c).isEmpty()) remaining.add(c);
            if (remaining.isEmpty()) break; // everything filled

            // Build a quick semantics hint for each column being extracted
            StringBuilder colHints = new StringBuilder();
            for (String c : remaining) {
                String lc = c.toLowerCase();
                if (lc.contains("comparator")) {
                    colHints.append("  • ").append(c).append(": the treatment/intervention this arm was compared AGAINST in the trial — a DIFFERENT thing than this arm's own intervention.\n");
                } else if (lc.contains("intervention") || lc.contains("treatment")) {
                    colHints.append("  • ").append(c).append(": the treatment regimen received by this specific arm.\n");
                } else if (lc.contains("sample size") || lc.contains("n =") || lc.equals("n")) {
                    colHints.append("  • ").append(c).append(": the number of patients in THIS ARM specifically (not total trial).\n");
                } else if (lc.contains("outcome") || lc.contains("finding")) {
                    colHints.append("  • ").append(c).append(": the results/endpoints reported SPECIFICALLY for this arm.\n");
                }
            }
            String colHintStr = colHints.length() > 0
                ? "\n\nColumn meaning hints:\n" + colHints.toString()
                : "";

            String sys = "You are a systematic literature review assistant. " + fmtNote +
                    "You are given page images for pages " + (from+1) + "-" + to +
                    " of the paper, plus the full extracted text. " +
                    "Extract ONLY the columns the user lists. " +
                    "Respond ONLY with a JSON object mapping each column to the extracted " +
                    "value as a string. If the value is NOT found in these pages, use an " +
                    "empty string — do NOT guess. Be concise and faithful to the source." +
                    colHintStr + rowCtxNote;
            String user;
            try {
                user = "Columns to extract: " + M.writeValueAsString(remaining) +
                        "\n\nAdditional instructions: " +
                        (extraInstructions.isEmpty() ? "(none)" : extraInstructions) +
                        "\n\nFull paper text (for context):\n" + text;
            } catch (Exception e) { continue; }

            try {
                lastCallMs = System.currentTimeMillis();
                String content = callOpenAIVision(sys, user, imgs, true);
                JsonNode j = M.readTree(content);
                for (String c : remaining) {
                    JsonNode v = j.get(c);
                    if (v != null && !v.isNull() && !v.asText().isBlank()) {
                        merged.put(c, v.asText());
                    }
                }
            } catch (Exception ex) {
                Platform.runLater(() -> appendChat("system",
                        "  Chunk " + chunkNum + " failed: " + ex.getMessage()));
            }
        }
        return merged;
    }

    String callOpenAIVision(String sys, String userText, List<String> imageDataUrls, boolean jsonMode)
            throws IOException {
        if (OPENAI_KEY.isEmpty()) throw new IOException("OPENAI_API_KEY not configured in .env");
        ObjectNode body = M.createObjectNode();
        body.put("model", MODEL);
        body.put("temperature", 0.1);
        if (jsonMode) body.set("response_format", M.createObjectNode().put("type", "json_object"));
        ArrayNode msgs = body.putArray("messages");
        msgs.addObject().put("role", "system").put("content", sys);
        ObjectNode userMsg = msgs.addObject();
        userMsg.put("role", "user");
        ArrayNode content = userMsg.putArray("content");
        content.addObject().put("type", "text").put("text", userText);
        for (String url : imageDataUrls) {
            ObjectNode imgBlock = content.addObject();
            imgBlock.put("type", "image_url");
            imgBlock.putObject("image_url").put("url", url).put("detail", "high");
        }
        RequestBody rb = RequestBody.create(M.writeValueAsBytes(body), MediaType.get("application/json"));
        return executeWithRetry(rb, "vision");
    }

    /** Execute an OpenAI request with automatic retry on 429 rate-limit errors. */
    String executeWithRetry(RequestBody rb, String kind) throws IOException {
        final int maxAttempts = 5;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (stopRequested) throw new IOException("Cancelled by user");
            Request req = new Request.Builder()
                    .url("https://api.openai.com/v1/chat/completions")
                    .header("Authorization", "Bearer " + OPENAI_KEY)
                    .post(rb)
                    .build();
            okhttp3.Call call = HTTP.newCall(req);
            activeCalls.add(call);
            try (Response resp = call.execute()) {
                String s = resp.body() != null ? resp.body().string() : "";
                if (resp.code() == 429) {
                    long waitMs = parseRetryAfterMs(s, resp.header("retry-after"));
                    // Add safety buffer so we're past the quota window
                    waitMs = Math.max(waitMs + 2000, 5000);
                    if (attempt >= maxAttempts) {
                        throw new IOException("OpenAI 429 after " + maxAttempts + " retries: " + s);
                    }
                    final long wm = waitMs;
                    final int att = attempt;
                    Platform.runLater(() -> appendChat("system",
                            String.format("Rate-limited (429). Waiting %.1fs before retry %d/%d…",
                                    wm / 1000.0, att + 1, maxAttempts)));
                    try { Thread.sleep(waitMs); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted during rate-limit wait");
                    }
                    continue;
                }
                if (!resp.isSuccessful()) throw new IOException("OpenAI " + resp.code() + ": " + s);
                JsonNode n = M.readTree(s);
                reportUsage(n, kind);
                return n.get("choices").get(0).get("message").get("content").asText();
            } finally {
                activeCalls.remove(call);
            }
        }
        throw new IOException("OpenAI: exhausted retries");
    }

    /** Parse retry-after (seconds) from OpenAI error response or header. */
    long parseRetryAfterMs(String body, String headerVal) {
        // Try header first (seconds)
        if (headerVal != null) {
            try { return (long) (Double.parseDouble(headerVal.trim()) * 1000); } catch (Exception ignored) {}
        }
        // Parse "Please try again in 4.654s" from message
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("try again in ([0-9.]+)(ms|s)").matcher(body);
            if (m.find()) {
                double v = Double.parseDouble(m.group(1));
                return m.group(2).equals("ms") ? (long) v : (long) (v * 1000);
            }
        } catch (Exception ignored) {}
        return 15_000; // default 15s
    }

    void reportUsage(JsonNode responseJson, String callKind) {
        JsonNode u = responseJson.get("usage");
        if (u == null) return;
        long pt = u.path("prompt_tokens").asLong(0);
        long ct = u.path("completion_tokens").asLong(0);
        long tt = u.path("total_tokens").asLong(pt + ct);
        long totPrompt = TOTAL_PROMPT_TOKENS.addAndGet(pt);
        long totComp = TOTAL_COMPLETION_TOKENS.addAndGet(ct);
        long totAll = totPrompt + totComp;
        Platform.runLater(() -> appendChat("system",
                String.format("API [%s]: %,d prompt + %,d completion = %,d tokens  |  session total: %,d",
                        callKind, pt, ct, tt, totAll)));
    }

    // ---------- OpenAI ----------
    String callOpenAI(List<Map<String, String>> messages, boolean jsonMode) throws IOException {
        if (OPENAI_KEY.isEmpty()) throw new IOException("OPENAI_API_KEY not configured in .env");
        ObjectNode body = M.createObjectNode();
        body.put("model", MODEL);
        body.put("temperature", 0.1);
        if (jsonMode) body.set("response_format", M.createObjectNode().put("type", "json_object"));
        ArrayNode msgs = body.putArray("messages");
        for (Map<String, String> mm : messages) {
            ObjectNode n = msgs.addObject();
            n.put("role", mm.get("role"));
            n.put("content", mm.get("content"));
        }
        RequestBody rb = RequestBody.create(M.writeValueAsBytes(body), MediaType.get("application/json"));
        return executeWithRetry(rb, "chat");
    }

    // ---------- Autofill single cell ----------
    void autofillSelectedCell() {
        Map<String, String> row = table.getSelectionModel().getSelectedItem();
        TablePosition<?, ?> pos = table.getFocusModel().getFocusedCell();
        if (row == null || pos == null || pos.getColumn() < 1) {
            alert("Click a cell in the spreadsheet first (not the Source File column).");
            return;
        }
        String colName = table.getColumns().get(pos.getColumn()).getText();
        String pdfId = row.get("_pdf_id");
        PdfEntry pe = null;
        for (PdfEntry p : pdfs) if (p.id.equals(pdfId)) { pe = p; break; }
        if (pe == null) { alert("No PDF associated with this row."); return; }

        final PdfEntry target = pe;
        final Map<String, String> targetRow = row;
        appendChat("system", "Autofilling \"" + colName + "\" from " + pe.filename + "…");
        resetStopFlag();

        // Row context = all other filled cells in this row
        Map<String, String> rowCtx = new LinkedHashMap<>();
        for (String c : columns) {
            if (c.equals(colName)) continue;
            String v = row.get(c);
            if (v != null && !v.isBlank()) rowCtx.put(c, v);
        }

        Task<Void> task = new Task<>() {
            @Override protected Void call() throws Exception {
                Map<String, String> result = chunkedExtract(target,
                        List.of(colName), "Focus specifically on extracting: " + colName, rowCtx);
                String value = result.getOrDefault(colName, "");
                Platform.runLater(() -> {
                    if (value.isEmpty()) {
                        appendChat("system", "No value found for \"" + colName + "\".");
                    } else {
                        targetRow.put(colName, value);
                        table.refresh();
                        appendChat("system", "Filled \"" + colName + "\": " + value);
                    }
                });
                return null;
            }
        };
        task.setOnFailed(e -> appendChat("system",
                "Autofill error: " + task.getException().getMessage()));
        new Thread(task, "autofill-cell").start();
    }

    // ---------- Autofill entire selected row ----------
    void autofillSelectedRow() {
        Map<String, String> row = table.getSelectionModel().getSelectedItem();
        if (row == null) { alert("Select a row first."); return; }
        PdfEntry pe = resolvePdfForRow(row);
        if (pe == null) { alert("No PDF to pull from. Upload one first."); return; }
        final PdfEntry target = pe;
        final Map<String, String> targetRow = row;

        // Row context = all filled cells
        Map<String, String> rowCtx = new LinkedHashMap<>();
        for (String c : columns) {
            String v = row.get(c);
            if (v != null && !v.isBlank()) rowCtx.put(c, v);
        }
        // Columns to fill = all empty non-internal ones
        List<String> emptyCols = new ArrayList<>();
        for (String c : columns) {
            String v = row.get(c);
            if (v == null || v.isBlank()) emptyCols.add(c);
        }
        if (emptyCols.isEmpty()) { alert("Row is already full."); return; }
        resetStopFlag();

        String ctxLabel = rowCtx.entrySet().stream()
                .filter(e -> !e.getKey().startsWith("_"))
                .map(e -> e.getKey() + "=" + e.getValue())
                .limit(3)
                .reduce((a, b) -> a + ", " + b).orElse("(no subgroup context)");
        appendChat("system", "Autofilling row from " + pe.filename +
                " [" + ctxLabel + "] — " + emptyCols.size() + " fields");

        Task<Void> task = new Task<>() {
            @Override protected Void call() throws Exception {
                Map<String, String> result = chunkedExtract(target, emptyCols,
                        "Read the ROW CONTEXT carefully. Extract values SPECIFIC to that " +
                        "subgroup/arm/intervention — not the overall study population.", rowCtx);
                Platform.runLater(() -> {
                    result.forEach((k, v) -> { if (v != null && !v.isEmpty()) targetRow.put(k, v); });
                    table.refresh();
                    appendChat("system", "Row autofill done.");
                });
                return null;
            }
        };
        task.setOnFailed(e -> appendChat("system",
                "Autofill-row error: " + task.getException().getMessage()));
        new Thread(task, "autofill-row").start();
    }

    /** Find the PDF this row should pull from. Prefer _pdf_id, then _filename match, then single PDF fallback. */
    PdfEntry resolvePdfForRow(Map<String, String> row) {
        String pid = row.get("_pdf_id");
        if (pid != null && !pid.isEmpty()) {
            for (PdfEntry p : pdfs) if (p.id.equals(pid)) return p;
        }
        String fn = row.get("_filename");
        if (fn != null && !fn.isEmpty()) {
            for (PdfEntry p : pdfs) if (p.filename.equals(fn)) return p;
        }
        // Single-PDF fallback: auto-link
        if (pdfs.size() == 1) {
            PdfEntry only = pdfs.get(0);
            row.put("_pdf_id", only.id);
            if (fn == null || fn.isEmpty()) row.put("_filename", only.filename);
            return only;
        }
        return null;
    }

    /** Check if a row has any non-internal, non-empty cell. */
    boolean rowHasData(Map<String, String> row) {
        for (String c : columns) {
            String v = row.get(c);
            if (v != null && !v.isBlank()) return true;
        }
        return false;
    }

    // ---------- Extract ----------
    void runExtractAll(String extraInstructions) {
        if (pdfs.isEmpty()) { alert("Upload PDFs first."); return; }
        // Process every row that has ANY data in it — auto-link to PDF if needed.
        List<Map<String, String>> toRunRows = new ArrayList<>();
        for (Map<String, String> r : rows) {
            if (!rowHasData(r) && (r.get("_pdf_id") == null || r.get("_pdf_id").isEmpty())) continue;
            PdfEntry pe = resolvePdfForRow(r);
            if (pe != null) toRunRows.add(r);
        }
        if (toRunRows.isEmpty()) {
            alert("No rows to extract. Fill in at least one cell in each row (e.g. subgroup/intervention), " +
                  "or make sure rows are linked to a PDF.");
            return;
        }
        resetStopFlag();
        List<String> cols = new ArrayList<>(columns);
        appendChat("system", "Extracting into " + toRunRows.size() + " row(s)…");

        Task<Void> task = new Task<>() {
            @Override protected Void call() {
                for (Map<String, String> row : toRunRows) {
                    PdfEntry pe = resolvePdfForRow(row);
                    if (pe == null) continue;
                    final PdfEntry pef = pe;

                    // Build row context: existing non-empty cell values
                    Map<String, String> rowCtx = new LinkedHashMap<>();
                    for (String c : columns) {
                        String v = row.get(c);
                        if (v != null && !v.isBlank()) rowCtx.put(c, v);
                    }
                    // Only extract columns that are currently empty
                    List<String> emptyCols = new ArrayList<>();
                    for (String c : cols) {
                        String v = row.get(c);
                        if (v == null || v.isBlank()) emptyCols.add(c);
                    }

                    String ctxLabel = rowCtx.entrySet().stream()
                            .filter(e -> !e.getKey().startsWith("_"))
                            .map(e -> e.getKey() + "=" + e.getValue())
                            .limit(3)
                            .reduce((a, b) -> a + ", " + b).orElse("(no context)");
                    Platform.runLater(() -> appendChat("system",
                            "Row from " + pef.filename + " [" + ctxLabel + "] — " +
                            emptyCols.size() + " fields to fill"));

                    if (emptyCols.isEmpty()) continue;

                    Map<String, String> extracted;
                    try {
                        extracted = chunkedExtract(pe, emptyCols, extraInstructions, rowCtx);
                    } catch (Exception ex) {
                        Platform.runLater(() -> appendChat("system",
                                "Extract failed: " + ex.getMessage()));
                        continue;
                    }
                    Platform.runLater(() -> {
                        extracted.forEach((k, v) -> { if (!v.isEmpty()) row.put(k, v); });
                        table.refresh();
                    });
                }
                Platform.runLater(() -> appendChat("system", "Done."));
                return null;
            }
        };
        new Thread(task, "extract").start();
    }

    // ---------- Chat ----------
    void sendChat(ChatSession s) {
        if (s == null) return;
        String msg = s.input.getText().trim();
        if (msg.isEmpty()) return;
        s.input.clear();
        appendChatTo(s, "user", msg);
        s.history.add(Map.of("role", "user", "content", msg));

        StringBuilder summary = new StringBuilder();
        for (PdfEntry p : pdfs) summary.append("- [").append(p.id).append("] ").append(p.filename).append("\n");
        if (summary.length() == 0) summary.append("(no PDFs uploaded)");

        // Build PDF text context — include bestText for each PDF (capped)
        StringBuilder pdfContext = new StringBuilder();
        for (PdfEntry p : pdfs) {
            String bt = p.bestText();
            String capped = bt.length() > 30_000 ? bt.substring(0, 30_000) + "\n...[truncated]" : bt;
            pdfContext.append("\n\n=== ").append(p.filename).append(" ===\n").append(capped);
        }

        String sys = "You are an assistant helping with a systematic literature review.\n" +
                "Current spreadsheet columns: " + columns + "\n" +
                "Uploaded PDFs:\n" + summary + "\n\n" +
                "IMPORTANT RULES:\n" +
                "1. When the user asks a QUESTION about the papers (e.g. 'what is the sample size?', " +
                "'how many patients had ECOG 0?'), ANSWER DIRECTLY from the paper text below. " +
                "Do NOT trigger an extraction action. Just give the answer.\n" +
                "2. ONLY use the action block when the user explicitly asks to FILL THE SPREADSHEET " +
                "or extract data INTO COLUMNS (e.g. 'extract study design and sample size into the sheet', " +
                "'add a column for funding source and fill it'). In that case, include:\n" +
                "```action\n{\"type\":\"extract\",\"columns\":[\"col1\"],\"instructions\":\"...\"}\n```\n" +
                "3. Use existing columns when possible; add new ones only if requested.\n\n" +
                "Paper text for reference:\n" + pdfContext;

        List<Map<String, String>> msgs = new ArrayList<>();
        msgs.add(Map.of("role", "system", "content", sys));
        int start = Math.max(0, s.history.size() - 10);
        for (int i = start; i < s.history.size(); i++) msgs.add(s.history.get(i));

        Task<String> task = new Task<>() {
            @Override protected String call() throws Exception { return callOpenAI(msgs, false); }
        };
        task.setOnSucceeded(e -> {
            String reply = task.getValue();
            JsonNode action = null;
            int si = reply.indexOf("```action");
            if (si >= 0) {
                int cs = si + "```action".length();
                int ce = reply.indexOf("```", cs);
                if (ce > 0) {
                    try { action = M.readTree(reply.substring(cs, ce).trim()); } catch (Exception ignored) {}
                    reply = (reply.substring(0, si) + reply.substring(ce + 3)).trim();
                }
            }
            appendChatTo(s, "assistant", reply);
            s.history.add(Map.of("role", "assistant", "content", reply));
            if (action != null && action.has("type") && "extract".equals(action.get("type").asText())) {
                JsonNode colsN = action.get("columns");
                if (colsN != null && colsN.isArray()) {
                    for (JsonNode c : colsN) {
                        String nm = c.asText();
                        if (!columns.contains(nm)) {
                            columns.add(nm);
                            for (Map<String, String> r : rows) r.putIfAbsent(nm, "");
                        }
                    }
                    rebuildTableColumns();
                }
                String instr = action.has("instructions") ? action.get("instructions").asText() : "";
                runExtractAll(instr);
            }
        });
        task.setOnFailed(e -> appendChatTo(s, "system", "Chat error: " + task.getException().getMessage()));
        new Thread(task, "chat").start();
    }

    void appendChatTo(ChatSession s, String role, String text) {
        if (s == null) return;
        Platform.runLater(() -> {
            String prefix = switch (role) {
                case "user" -> "\nYou: ";
                case "assistant" -> "\nAssistant: ";
                default -> "\n[system] ";
            };
            s.log.appendText(prefix + text + "\n");
            s.updateContextDisplay();
        });
    }

    // appendChat -> routes system messages to the active chat tab
    void appendChat(String role, String text) { appendChatTo(currentSession(), role, text); }

    // ---------- Pop-out / dock ----------
    void popOut(BorderPane panel, String title) {
        if (poppedStages.containsKey(panel)) { poppedStages.get(panel).toFront(); return; }
        int idx = mainSplit.getItems().indexOf(panel);
        double[] divs = mainSplit.getDividerPositions();
        if (idx < 0) return;
        mainSplit.getItems().remove(panel);
        if (divs.length > 0 && mainSplit.getDividers().size() > 0) {
            mainSplit.setDividerPositions(divs);
        }
        Stage s = new Stage();
        s.setTitle(title);
        BorderPane wrap = new BorderPane(panel);
        s.setScene(new Scene(wrap, 700, 800));
        s.setOnCloseRequest(ev -> {
            wrap.setCenter(null);
            int want = originalIndex.getOrDefault(panel, mainSplit.getItems().size());
            int insertAt = Math.min(want, mainSplit.getItems().size());
            // Re-insert keeping correct relative order
            List<Node> items = mainSplit.getItems();
            int pos = 0;
            for (Node n : items) {
                Integer oi = originalIndex.get(n);
                if (oi != null && oi < want) pos++;
            }
            mainSplit.getItems().add(Math.min(pos, items.size()), panel);
            poppedStages.remove(panel);
        });
        poppedStages.put(panel, s);
        s.show();
    }

    // ---------- Export ----------
    void exportXlsx() {
        FileChooser fc = new FileChooser();
        fc.setTitle("Save extraction sheet");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("Excel", "*.xlsx"));
        fc.setInitialFileName("extraction.xlsx");
        File out = fc.showSaveDialog(null);
        if (out == null) return;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            Sheet sh = wb.createSheet("Extraction");
            Row h = sh.createRow(0);
            h.createCell(0).setCellValue("Source File");
            for (int i = 0; i < columns.size(); i++) h.createCell(i + 1).setCellValue(columns.get(i));
            for (int r = 0; r < rows.size(); r++) {
                Row row = sh.createRow(r + 1);
                Map<String, String> src = rows.get(r);
                row.createCell(0).setCellValue(src.getOrDefault("_filename", ""));
                for (int i = 0; i < columns.size(); i++) {
                    row.createCell(i + 1).setCellValue(src.getOrDefault(columns.get(i), ""));
                }
            }
            for (int i = 0; i <= columns.size(); i++) sh.autoSizeColumn(i);
            try (FileOutputStream fos = new FileOutputStream(out)) { wb.write(fos); }
            appendChat("system", "Exported: " + out.getAbsolutePath());
        } catch (Exception ex) {
            alert("Export failed: " + ex.getMessage());
        }
    }

    // ---------- utility ----------
    void alert(String msg) { new Alert(Alert.AlertType.INFORMATION, msg).showAndWait(); }

    @Override
    public void stop() {
        for (Stage s : new ArrayList<>(poppedStages.values())) {
            try { s.close(); } catch (Exception ignored) {}
        }
        for (PdfEntry p : pdfs) {
            try { p.doc.close(); } catch (Exception ignored) {}
        }
    }
}
