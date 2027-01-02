package cn.keevol.keenotes.mobilefx;

import cn.keevol.keenotes.mobilefx.utils.DateTimeUtil;
import cn.keevol.keenotes.mobilefx.search.SearchStore;
import javafx.application.Platform;
import javafx.beans.property.IntegerProperty;
import javafx.beans.property.SimpleIntegerProperty;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;

/**
 * 本地缓存服务，管理客户端的SQLite数据库
 * - 存储从服务器同步的笔记（已解密内容，用于搜索）
 * - 存储同步状态（last_sync_id）
 * <p>
 * 平台支持：
 * - Desktop 和 Android 都使用 SQLite JDBC (org.sqlite.JDBC)
 * - Android 需要包含 ARM64 原生库
 */
public class LocalCacheService {
    private static final Logger logger = AppLogger.getLogger(LocalCacheService.class);
    private static final String DB_NAME = "keenotes_cache.db";
    private static final DateTimeFormatter DB_TIMESTAMP_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static LocalCacheService instance;
    private String dbPathString;
    private Connection connection;
    private final CryptoService cryptoService;
    private volatile boolean initialized = false;
    private volatile boolean closed = false;
    private volatile String searchEpoch;

    // 所有 JDBC 操作的同步锁 — Connection 不是线程安全的，
    // 重连期间 cryptoExecutor 写库和 UI reload 线程读库会并发访问同一个 Connection
    private final Object dbLock = new Object();

    // 用于追踪初始化步骤
    private volatile String initStep = "not started";

    // Reactive property for note count
    private final IntegerProperty noteCountProperty = new SimpleIntegerProperty(0);

    // Data change listeners
    private final List<NoteChangeListener> changeListeners = new CopyOnWriteArrayList<>();

    // Background listeners notified after SearchStore mutations commit
    private final List<Runnable> searchDataListeners = new CopyOnWriteArrayList<>();

    /**
     * Listener interface for note data changes
     */
    public interface NoteChangeListener {
        /**
         * Called when a single note is inserted (realtime update)
         */
        void onNoteInserted(NoteData note);

        /**
         * Called when multiple notes are inserted (batch sync)
         */
        void onNotesInserted(List<NoteData> notes);
    }

    /**
     * Add a listener for note data changes
     */
    public void addChangeListener(NoteChangeListener listener) {
        changeListeners.add(listener);
    }

    /**
     * Remove a listener
     */
    public void removeChangeListener(NoteChangeListener listener) {
        changeListeners.remove(listener);
    }

    public void addSearchDataListener(Runnable listener) {
        if (listener != null) searchDataListeners.add(listener);
    }

    public void removeSearchDataListener(Runnable listener) {
        if (listener != null) searchDataListeners.remove(listener);
    }

    private void notifySearchDataChanged() {
        for (Runnable listener : searchDataListeners) {
            try {
                listener.run();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * Notify listeners of single note insertion
     */
    private void notifyNoteInserted(NoteData note) {
        for (NoteChangeListener listener : changeListeners) {
            try {
                listener.onNoteInserted(note);
            } catch (Exception e) {
                // Ignore listener errors
            }
        }
    }

    /**
     * Notify listeners of batch note insertion
     */
    private void notifyNotesInserted(List<NoteData> notes) {
        for (NoteChangeListener listener : changeListeners) {
            try {
                listener.onNotesInserted(notes);
            } catch (Exception e) {
                // Ignore listener errors
            }
        }
    }

    /**
     * Dispatch a single batch-change notification on the JavaFX thread.
     * Used after a reconnect sync has fully drained to avoid one UI reload per batch.
     */
    public void notifyBatchSyncApplied() {
        refreshNoteCount();
        Platform.runLater(() -> notifyNotesInserted(java.util.Collections.emptyList()));
    }

    private LocalCacheService() {
        this.cryptoService = new CryptoService();
        this.dbPathString = resolveDbPath();
    }

    public IntegerProperty noteCountProperty() {
        return noteCountProperty;
    }

    public static synchronized LocalCacheService getInstance() {
        if (instance == null) {
            instance = new LocalCacheService();
        }
        return instance;
    }

    public String getInitStep() {
        return initStep;
    }

    public synchronized void initialize() {
        if (!initialized) {
            initDatabase();
            initialized = true;
            // Initialize note count property
            refreshNoteCount();
        }
    }

    public boolean isInitialized() {
        return initialized;
    }

    public Path getDatabasePath() { return Path.of(dbPathString); }
    public String getSearchEpoch() { return searchEpoch; }

    private void ensureInitialized() {
        if (closed) {
            throw new IllegalStateException("LocalCacheService is closed");
        }
        if (!initialized) {
            synchronized (this) {
                if (!initialized) {
                    initialize();
                }
            }
        }
        ensureConnectionHealthy();
    }

    private String resolveDbPath() {
        try {
            String userHome = System.getProperty("user.home");
            if (userHome != null && !userHome.isEmpty()) {
                Path path = Path.of(userHome, ".keenotes", DB_NAME);
                Files.createDirectories(path.getParent());
                return path.toString();
            }
        } catch (Exception e) {
            // User home not available
        }

        // 3. 回退到临时目录
        String tempDir = System.getProperty("java.io.tmpdir", "/tmp");
        return tempDir + File.separator + DB_NAME;
    }

    private void initDatabase() {
        StringBuilder initLog = new StringBuilder();
        try {
            initStep = "checking platform";
            initLog.append("Platform: ").append("Desktop").append("\n");
            initLog.append("DB Path: ").append(dbPathString).append("\n");

            // 构建 JDBC URL
            initStep = "building JDBC URL";
            String jdbcUrl = "jdbc:sqlite:" + dbPathString;
            initLog.append("JDBC URL: ").append(jdbcUrl).append("\n");

            // 建立连接
            initStep = "connecting to DB";
            initLog.append("Connecting...\n");

            // Desktop: 使用标准 DriverManager
            Class.forName("org.sqlite.JDBC");
            connection = DriverManager.getConnection(jdbcUrl);
            logger.info("Connected to SQLite DB: " + dbPathString);

            // 通过 PRAGMA 语句设置 SQLite 优化参数（而不是在 URL 中拼接）
            initStep = "setting SQLite pragmas";
            applyPragmas(connection);

            if (connection == null || connection.isClosed()) {
                throw new SQLException("Failed to establish database connection - connection is null or closed");
            }
            initStep = "connected OK";
            initLog.append("Connected OK\n");

            // 创建表
            initStep = "creating tables";
            ensureSchema(connection);
            initStep = "completed";
            initLog.append("Database init completed OK");

        } catch (Exception e) {
            initLog.append("ERROR: ").append(e.getClass().getSimpleName())
                    .append(" - ").append(e.getMessage());
            throw new RuntimeException(initLog.toString(), e);
        }
    }

    private void applyPragmas(Connection conn) throws SQLException {
        try (Statement pragmaStmt = conn.createStatement()) {
            pragmaStmt.execute("PRAGMA journal_mode=WAL");
            pragmaStmt.execute("PRAGMA synchronous=NORMAL");
            pragmaStmt.execute("PRAGMA cache_size=10000");
            pragmaStmt.execute("PRAGMA busy_timeout=30000");
        }
    }

    private void ensureSchema(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(30);

            stmt.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS notes_cache (" +
                            "  id INTEGER PRIMARY KEY, " +
                            "  content TEXT NOT NULL, " +
                            "  channel TEXT DEFAULT 'mobile', " +
                            "  created_at DATETIME DEFAULT CURRENT_TIMESTAMP, " +
                            "  encrypted_content TEXT, " +
                            "  is_dirty INTEGER DEFAULT 0" +
                            ")");

            stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_cache_created_at ON notes_cache(created_at)");
            stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_cache_content ON notes_cache(content)");

            stmt.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS sync_state (" +
                            "  id INTEGER PRIMARY KEY, " +
                            "  last_sync_id INTEGER DEFAULT -1, " +
                            "  last_sync_time DATETIME" +
                            ")");

            stmt.executeUpdate(
                    "INSERT OR IGNORE INTO sync_state (id, last_sync_id) VALUES (1, -1)");

            stmt.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS pending_notes (" +
                            "  id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "  content TEXT NOT NULL, " +
                            "  channel TEXT DEFAULT 'desktop', " +
                            "  created_at DATETIME DEFAULT CURRENT_TIMESTAMP, " +
                            "  encrypted_content TEXT, " +
                            "  request_id TEXT" +
                            ")");
            ensureColumnExists(stmt, "pending_notes", "encrypted_content", "TEXT");
            ensureColumnExists(stmt, "pending_notes", "request_id", "TEXT");
        }
        SearchStore.ensureSchema(conn);
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery("SELECT value FROM search_meta WHERE key='epoch'")) {
            if (rs.next()) searchEpoch = rs.getString(1);
        }
    }

    private void ensureColumnExists(Statement stmt, String tableName, String columnName, String columnDefinition)
            throws SQLException {
        boolean exists = false;
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
            while (rs.next()) {
                if (columnName.equalsIgnoreCase(rs.getString("name"))) {
                    exists = true;
                    break;
                }
            }
        }
        if (!exists) {
            stmt.executeUpdate("ALTER TABLE " + tableName + " ADD COLUMN " + columnName + " " + columnDefinition);
        }
    }

    private void ensureConnectionHealthy() {
        if (closed) {
            return;
        }
        synchronized (dbLock) {
            try {
                if (isConnectionHealthy(connection)) {
                    return;
                }
                logger.warning("SQLite connection unhealthy, attempting recovery");
                reconnectDatabaseLocked();
                logger.info("SQLite connection recovered successfully");
            } catch (Exception e) {
                logger.severe("SQLite connection recovery failed: " + e.getMessage());
            }
        }
    }

    private boolean isConnectionHealthy(Connection conn) {
        if (conn == null) {
            return false;
        }
        try {
            if (conn.isClosed()) {
                return false;
            }
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT 1")) {
                return rs.next();
            }
        } catch (SQLException e) {
            logger.warning("SQLite connection health check failed: " + e.getMessage());
            return false;
        }
    }

    private void reconnectDatabaseLocked() throws Exception {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException closeError) {
                logger.warning("Closing old SQLite connection failed during recovery: " + closeError.getMessage());
            }
            connection = null;
        }

        Class.forName("org.sqlite.JDBC");
        String jdbcUrl = "jdbc:sqlite:" + dbPathString;
        connection = DriverManager.getConnection(jdbcUrl);
        applyPragmas(connection);
        ensureSchema(connection);
    }


    // ==================== 数据操作方法（统一使用 JDBC）====================

    public void batchInsertNotes(List<NoteData> notes) throws SQLException {
        batchInsertNotes(notes, true);
    }

    public void batchInsertNotes(List<NoteData> notes, boolean notifyListeners) throws SQLException {
        ensureInitialized();
        if (notes.isEmpty()) return;

        String sql = "INSERT OR REPLACE INTO notes_cache (id, content, channel, created_at, encrypted_content) VALUES (?, ?, ?, ?, ?)";

        synchronized (dbLock) {
            boolean autoCommitChanged = false;
            SQLException failure = null;

            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                connection.setAutoCommit(false);
                autoCommitChanged = true;

                for (NoteData note : notes) {
                    pstmt.setLong(1, note.id);
                    pstmt.setString(2, note.content);
                    pstmt.setString(3, note.channel);
                    pstmt.setString(4, note.createdAt);
                    pstmt.setString(5, note.encryptedContent);
                    pstmt.addBatch();
                }

                pstmt.executeBatch();
                for (NoteData note : notes) SearchStore.recordSynced(connection, note.id, note.content, note.searchable);
                connection.commit();
            } catch (SQLException e) {
                failure = e;
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            } finally {
                if (autoCommitChanged) {
                    try {
                        connection.setAutoCommit(true);
                    } catch (SQLException resetError) {
                        if (failure != null) {
                            failure.addSuppressed(resetError);
                        } else {
                            throw resetError;
                        }
                    }
                }
            }
        }

        notifySearchDataChanged();

        if (notifyListeners) {
            // Update note count property
            refreshNoteCount();
            // Notify listeners of batch insertion (on JavaFX thread)
            Platform.runLater(() -> notifyNotesInserted(notes));
        }
    }

    public void insertNote(NoteData note) throws SQLException {
        batchInsertNotes(List.of(note), false);

        // Update note count property
        refreshNoteCount();

        // Notify listeners of single note insertion (on JavaFX thread)
        Platform.runLater(() -> notifyNoteInserted(note));
    }

    /**
     * Refresh note count property from database
     */
    private void refreshNoteCount() {
        try {
            int count = getLocalNoteCount();
            javafx.application.Platform.runLater(() -> noteCountProperty.set(count));
        } catch (Exception e) {
            // Ignore errors
        }
    }

    public List<NoteData> getNotesForReview(int days) {
        ensureInitialized();
        List<NoteData> results = new ArrayList<>();

        String sql = "SELECT id, content, channel, created_at FROM notes_cache WHERE created_at >= datetime('now', '-' || ? || ' days') ORDER BY created_at DESC LIMIT 100";

        synchronized (dbLock) {
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setInt(1, days);
                ResultSet rs = pstmt.executeQuery();

                while (rs.next()) {
                    results.add(new NoteData(
                            rs.getLong("id"),
                            rs.getString("content"),
                            rs.getString("channel"),
                            rs.getString("created_at"),
                            null
                    ));
                }
            } catch (SQLException e) {
                logger.warning("Review failed: " + e.getMessage());
            }
        }
        return results;
    }

    public List<NoteData> getNotesOnThisDay() {
        ensureInitialized();
        List<NoteData> results = new ArrayList<>();
        QuerySpec query = buildOnThisDayQuery();
        if (query == null) {
            return results;
        }

        String sql = "SELECT id, content, channel, created_at FROM notes_cache WHERE "
                + query.whereClause + " ORDER BY created_at DESC";

        synchronized (dbLock) {
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                bindQueryArgs(pstmt, query.args);
                try (ResultSet rs = pstmt.executeQuery()) {
                    while (rs.next()) {
                        results.add(new NoteData(
                                rs.getLong("id"),
                                rs.getString("content"),
                                rs.getString("channel"),
                                rs.getString("created_at"),
                                null
                        ));
                    }
                }
            } catch (SQLException e) {
                logger.warning("getNotesOnThisDay failed: " + e.getMessage());
            }
        }
        return results;
    }

    public int getNotesOnThisDayCount() {
        ensureInitialized();
        QuerySpec query = buildOnThisDayQuery();
        if (query == null) {
            return 0;
        }

        String sql = "SELECT COUNT(*) FROM notes_cache WHERE " + query.whereClause;

        synchronized (dbLock) {
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                bindQueryArgs(pstmt, query.args);
                try (ResultSet rs = pstmt.executeQuery()) {
                    if (rs.next()) {
                        return rs.getInt(1);
                    }
                }
            } catch (SQLException e) {
                logger.warning("getNotesOnThisDayCount failed: " + e.getMessage());
            }
        }
        return 0;
    }

    /**
     * Paginated notes from the same calendar day in past years.
     */
    public List<NoteData> getNotesOnThisDayPaged(int offset, int limit) {
        ensureInitialized();
        List<NoteData> results = new ArrayList<>();
        QuerySpec query = buildOnThisDayQuery();
        if (query == null) {
            return results;
        }

        String sql = "SELECT id, content, channel, created_at FROM notes_cache WHERE "
                + query.whereClause + " ORDER BY created_at DESC LIMIT ? OFFSET ?";

        synchronized (dbLock) {
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                bindQueryArgs(pstmt, query.args);
                int argCount = query.args.size();
                pstmt.setInt(argCount + 1, limit);
                pstmt.setInt(argCount + 2, offset);
                try (ResultSet rs = pstmt.executeQuery()) {
                    while (rs.next()) {
                        results.add(new NoteData(
                                rs.getLong("id"),
                                rs.getString("content"),
                                rs.getString("channel"),
                                rs.getString("created_at"),
                                null
                        ));
                    }
                }
            } catch (SQLException e) {
                logger.warning("getNotesOnThisDayPaged failed (offset=" + offset
                        + ", limit=" + limit + "): " + e.getMessage());
            }
        }
        return results;
    }

    public List<NoteData> getAllNotes() {
        ensureInitialized();
        List<NoteData> results = new ArrayList<>();
        String sql = "SELECT id, content, channel, created_at FROM notes_cache ORDER BY created_at DESC";

        synchronized (dbLock) {
            try (Statement stmt = connection.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {

                while (rs.next()) {
                    results.add(new NoteData(
                            rs.getLong("id"),
                            rs.getString("content"),
                            rs.getString("channel"),
                            rs.getString("created_at"),
                            null
                    ));
                }
            } catch (SQLException e) {
                logger.warning("getAllNotes failed: " + e.getMessage());
            }
        }
        return results;
    }

    /** Hydrate search hits in ranking order, as determined by LocalSearchEngine. */
    public List<NoteData> getNotesByIds(List<Long> ids) throws SQLException {
        ensureInitialized();
        if (ids.isEmpty()) return List.of();
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        java.util.Map<Long, NoteData> notes = new java.util.HashMap<>();
        synchronized (dbLock) {
            try (PreparedStatement p = connection.prepareStatement("SELECT id,content,channel,created_at FROM notes_cache WHERE id IN (" + placeholders + ")")) {
                for (int i = 0; i < ids.size(); i++) p.setLong(i + 1, ids.get(i));
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) notes.put(rs.getLong(1), new NoteData(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), null));
                }
            }
        }
        return ids.stream().map(notes::get).filter(java.util.Objects::nonNull).toList();
    }

    public void updateLastSyncId(long lastSyncId) throws SQLException {
        ensureInitialized();
        String sql = "UPDATE sync_state SET last_sync_id = ?, last_sync_time = datetime('now') WHERE id = 1";

        synchronized (dbLock) {
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setLong(1, lastSyncId);
                pstmt.executeUpdate();
            }
        }
    }

    public long getLastSyncId() {
        ensureInitialized();
        String sql = "SELECT last_sync_id FROM sync_state WHERE id = 1";

        synchronized (dbLock) {
            try (Statement stmt = connection.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {

                if (rs.next()) {
                    return rs.getLong("last_sync_id");
                }
            } catch (SQLException e) {
                logger.warning("getLastSyncId failed: " + e.getMessage());
            }
        }
        return -1;
    }

    public String getLastSyncTime() {
        ensureInitialized();
        String sql = "SELECT last_sync_time FROM sync_state WHERE id = 1";

        synchronized (dbLock) {
            try (Statement stmt = connection.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {

                if (rs.next()) {
                    return rs.getString("last_sync_time");
                }
            } catch (SQLException e) {
                logger.warning("getLastSyncTime failed: " + e.getMessage());
            }
        }
        return null;
    }

    public int getLocalNoteCount() {
        ensureInitialized();
        String sql = "SELECT COUNT(*) FROM notes_cache";

        synchronized (dbLock) {
            try (Statement stmt = connection.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {

                if (rs.next()) {
                    return rs.getInt(1);
                }
            } catch (SQLException e) {
                logger.warning("getLocalNoteCount failed: " + e.getMessage());
            }
        }
        return 0;
    }

    /**
     * Get notes with pagination for lazy loading
     *
     * @param offset Starting position (0-based)
     * @param limit  Number of notes to fetch
     * @return List of notes
     */
    public List<NoteData> getNotesPaged(int offset, int limit) {
        ensureInitialized();
        List<NoteData> results = new ArrayList<>();
        String sql = "SELECT id, content, channel, created_at FROM notes_cache ORDER BY created_at DESC LIMIT ? OFFSET ?";

        synchronized (dbLock) {
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setInt(1, limit);
                pstmt.setInt(2, offset);
                ResultSet rs = pstmt.executeQuery();

                while (rs.next()) {
                    results.add(new NoteData(
                            rs.getLong("id"),
                            rs.getString("content"),
                            rs.getString("channel"),
                            rs.getString("created_at"),
                            null
                    ));
                }
            } catch (SQLException e) {
                logger.warning("getNotesPaged failed (offset=" + offset + ", limit=" + limit + "): " + e.getMessage());
            }
        }
        return results;
    }

    /**
     * Get notes for review with pagination
     *
     * @param days   Number of days to look back
     * @param offset Starting position (0-based)
     * @param limit  Number of notes to fetch
     * @return List of notes
     */
    public List<NoteData> getNotesForReviewPaged(int days, int offset, int limit) {
        ensureInitialized();
        List<NoteData> results = new ArrayList<>();
        String sql = "SELECT id, content, channel, created_at FROM notes_cache WHERE created_at >= datetime('now', '-' || ? || ' days') ORDER BY created_at DESC LIMIT ? OFFSET ?";

        synchronized (dbLock) {
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setInt(1, days);
                pstmt.setInt(2, limit);
                pstmt.setInt(3, offset);
                try (ResultSet rs = pstmt.executeQuery()) {
                    while (rs.next()) {
                        results.add(new NoteData(
                                rs.getLong("id"),
                                rs.getString("content"),
                                rs.getString("channel"),
                                rs.getString("created_at"),
                                null
                        ));
                    }
                }
            } catch (SQLException e) {
                logger.warning("getNotesForReviewPaged failed (days=" + days + ", offset=" + offset
                        + ", limit=" + limit + "): " + e.getMessage());
            }
        }
        return results;
    }

    /**
     * Get count of notes for review period
     *
     * @param days Number of days to look back
     * @return Count of notes
     */
    public int getNotesCountForReview(int days) {
        ensureInitialized();
        String sql = "SELECT COUNT(*) FROM notes_cache WHERE created_at >= datetime('now', '-' || ? || ' days')";

        synchronized (dbLock) {
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setInt(1, days);
                try (ResultSet rs = pstmt.executeQuery()) {
                    if (rs.next()) {
                        return rs.getInt(1);
                    }
                }
            } catch (SQLException e) {
                logger.warning("getNotesCountForReview failed: " + e.getMessage());
            }
        }
        return 0;
    }

    public String getOldestNoteDate() {
        ensureInitialized();
        String sql = "SELECT MIN(created_at) FROM notes_cache";

        synchronized (dbLock) {
            try (Statement stmt = connection.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {

                if (rs.next()) {
                    return rs.getString(1);
                }
            } catch (SQLException e) {
                logger.warning("getOldestNoteDate failed: " + e.getMessage());
            }
        }
        return null;
    }

    private QuerySpec buildOnThisDayQuery() {
        LocalDate localDate = LocalDate.now();
        ZoneId zoneId = ZoneId.systemDefault();
        List<String> clauses = new ArrayList<>();
        List<String> args = new ArrayList<>();

        for (int year = 2000; year < localDate.getYear(); year++) {
            try {
                String startUtc = localDate.withYear(year)
                        .atStartOfDay(zoneId)
                        .withZoneSameInstant(ZoneOffset.UTC)
                        .toLocalDateTime()
                        .format(DB_TIMESTAMP_FORMATTER);
                String endUtc = localDate.withYear(year)
                        .atTime(23, 59, 59)
                        .atZone(zoneId)
                        .withZoneSameInstant(ZoneOffset.UTC)
                        .toLocalDateTime()
                        .format(DB_TIMESTAMP_FORMATTER);

                clauses.add("(created_at >= ? AND created_at <= ?)");
                args.add(startUtc);
                args.add(endUtc);
            } catch (DateTimeException ignored) {
                // Skip invalid local dates such as Feb 29 in non-leap years.
            }
        }

        if (clauses.isEmpty()) {
            return null;
        }

        return new QuerySpec(String.join(" OR ", clauses), args);
    }

    private void bindQueryArgs(PreparedStatement pstmt, List<String> args) throws SQLException {
        for (int i = 0; i < args.size(); i++) {
            pstmt.setString(i + 1, args.get(i));
        }
    }

    public void close() {
        closed = true;
        initialized = false;
        synchronized (dbLock) {
            try {
                if (connection != null && !connection.isClosed()) {
                    connection.close();
                }
            } catch (SQLException e) {
                // Failed to close database
            }
            connection = null;
        }
    }

    public String buildDiagnosticsSnapshot() {
        ensureInitialized();
        synchronized (dbLock) {
            StringBuilder sb = new StringBuilder();
            sb.append("=== KeeNotes Diagnostics Snapshot ===").append(System.lineSeparator());
            sb.append("time=").append(java.time.LocalDateTime.now()).append(System.lineSeparator());
            sb.append("dbPath=").append(dbPathString).append(System.lineSeparator());

            boolean healthy = isConnectionHealthy(connection);
            sb.append("dbConnectionHealthy=").append(healthy).append(System.lineSeparator());

            try {
                sb.append("localNoteCount=").append(getLocalNoteCount()).append(System.lineSeparator());
            } catch (Exception e) {
                sb.append("localNoteCount=ERROR: ").append(e.getMessage()).append(System.lineSeparator());
            }

            try {
                sb.append("pendingNoteCount=").append(getPendingNoteCount()).append(System.lineSeparator());
            } catch (Exception e) {
                sb.append("pendingNoteCount=ERROR: ").append(e.getMessage()).append(System.lineSeparator());
            }

            try {
                sb.append("lastSyncId=").append(getLastSyncId()).append(System.lineSeparator());
            } catch (Exception e) {
                sb.append("lastSyncId=ERROR: ").append(e.getMessage()).append(System.lineSeparator());
            }

            try {
                sb.append("lastSyncTime=").append(getLastSyncTime()).append(System.lineSeparator());
            } catch (Exception e) {
                sb.append("lastSyncTime=ERROR: ").append(e.getMessage()).append(System.lineSeparator());
            }

            sb.append("initStep=").append(initStep).append(System.lineSeparator());
            sb.append("initialized=").append(initialized).append(System.lineSeparator());
            return sb.toString();
        }
    }

    public void resetSyncState() {
        ensureInitialized();
        synchronized (dbLock) {
            try (Statement stmt = connection.createStatement()) {
                stmt.executeUpdate("UPDATE sync_state SET last_sync_id = -1, last_sync_time = NULL WHERE id = 1");
            } catch (SQLException e) {
                throw new RuntimeException("Failed to reset sync state", e);
            }
        }
    }

    public void clearAllData() {
        ensureInitialized();
        synchronized (dbLock) {
            try (Statement stmt = connection.createStatement()) {
                connection.setAutoCommit(false);
                stmt.executeUpdate("DELETE FROM notes_cache");
                stmt.executeUpdate("UPDATE sync_state SET last_sync_id = -1, last_sync_time = NULL WHERE id = 1");
                SearchStore.clear(connection);
                connection.commit();
                try (ResultSet rs = stmt.executeQuery("SELECT value FROM search_meta WHERE key='epoch'")) { rs.next(); searchEpoch = rs.getString(1); }
            } catch (SQLException e) {
                try { connection.rollback(); } catch (SQLException rollback) { e.addSuppressed(rollback); }
                throw new RuntimeException("Failed to clear cache data", e);
            } finally {
                try { connection.setAutoCommit(true); } catch (SQLException e) { throw new RuntimeException(e); }
            }
        }

        notifySearchDataChanged();

        // Update note count property to 0
        refreshNoteCount();
    }

    // ==================== Pending Notes (离线暂存) ====================

    // Reactive property for pending note count
    private final IntegerProperty pendingNoteCountProperty = new SimpleIntegerProperty(0);

    public IntegerProperty pendingNoteCountProperty() {
        return pendingNoteCountProperty;
    }

    private void refreshPendingNoteCount() {
        int count = getPendingNoteCount();
        Platform.runLater(() -> pendingNoteCountProperty.set(count));
    }

    public void insertPendingNote(String content, String channel) throws SQLException {
        insertPendingNote(content, channel, DateTimeUtil.getCurrentUtcTimestamp());
    }

    public void insertPendingNote(String content, String channel, String createdAtUtc) throws SQLException {
        insertPendingNote(content, channel, createdAtUtc, null, null);
    }

    public void insertPendingNote(ApiServiceV2.PreparedNote note) throws SQLException {
        insertPendingNote(note.content(), note.channel(), note.createdAt(), note.encryptedContent(), note.requestId());
    }

    public void insertPendingNote(String content, String channel, String createdAtUtc,
                                  String encryptedContent, String requestId) throws SQLException {
        ensureInitialized();
        String sql = "INSERT INTO pending_notes (content, channel, created_at, encrypted_content, request_id) VALUES (?, ?, ?, ?, ?)";
        synchronized (dbLock) {
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setString(1, content);
                pstmt.setString(2, channel);
                pstmt.setString(3, DateTimeUtil.requireUtcStorageFormat(createdAtUtc));
                pstmt.setString(4, encryptedContent);
                pstmt.setString(5, requestId);
                pstmt.executeUpdate();
            }
        }
        refreshPendingNoteCount();
    }

    public List<PendingNoteData> getPendingNotes() {
        ensureInitialized();
        List<PendingNoteData> notes = new ArrayList<>();
        String sql = "SELECT id, content, channel, created_at, encrypted_content, request_id FROM pending_notes ORDER BY created_at ASC";
        synchronized (dbLock) {
            try (Statement stmt = connection.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) {
                    notes.add(new PendingNoteData(
                            rs.getLong("id"),
                            rs.getString("content"),
                            rs.getString("channel"),
                            rs.getString("created_at"),
                            rs.getString("encrypted_content"),
                            rs.getString("request_id")
                    ));
                }
            } catch (SQLException e) {
                logger.warning("Failed to load pending notes: " + e.getClass().getName());
            }
        }
        return notes;
    }

    public void deletePendingNote(long id) throws SQLException {
        ensureInitialized();
        String sql = "DELETE FROM pending_notes WHERE id = ?";
        synchronized (dbLock) {
            try (PreparedStatement pstmt = connection.prepareStatement(sql)) {
                pstmt.setLong(1, id);
                pstmt.executeUpdate();
            }
        }
        refreshPendingNoteCount();
    }

    public int getPendingNoteCount() {
        ensureInitialized();
        synchronized (dbLock) {
            try (Statement stmt = connection.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM pending_notes")) {
                if (rs.next()) return rs.getInt(1);
            } catch (SQLException e) {
                logger.warning("Failed to count pending notes: " + e.getClass().getName());
            }
        }
        return 0;
    }

    public static class PendingNoteData {
        public final long id;
        public final String content;
        public final String channel;
        public final String createdAt;
        public final String encryptedContent;
        public final String requestId;

        public PendingNoteData(long id, String content, String channel, String createdAt) {
            this(id, content, channel, createdAt, null, null);
        }

        public PendingNoteData(long id, String content, String channel, String createdAt,
                               String encryptedContent, String requestId) {
            this.id = id;
            this.content = content;
            this.channel = channel;
            this.createdAt = createdAt;
            this.encryptedContent = encryptedContent;
            this.requestId = requestId;
        }

        public boolean hasPreparedPayload() {
            return encryptedContent != null && !encryptedContent.isBlank()
                    && requestId != null && !requestId.isBlank();
        }

        public ApiServiceV2.PreparedNote toPreparedNote() {
            return new ApiServiceV2.PreparedNote(content, encryptedContent, channel, createdAt, requestId);
        }
    }

    // ==================== 数据传输对象 ====================

    public static class NoteData {
        public final long id;
        public final String content;
        public final String channel;
        public final String createdAt;
        public final String encryptedContent;

        public final boolean searchable;

        public NoteData(long id, String content, String channel, String createdAt, String encryptedContent) {
            this(id, content, channel, createdAt, encryptedContent,
                    content != null && (encryptedContent == null || !content.equals(encryptedContent)));
        }

        public NoteData(long id, String content, String channel, String createdAt, String encryptedContent, boolean searchable) {
            this.id = id;
            this.content = content;
            this.channel = channel;
            this.createdAt = createdAt;
            this.encryptedContent = encryptedContent;
            this.searchable = searchable;
        }

        @Override
        public String toString() {
            return String.format("NoteData{id=%d, content='%s', channel='%s', createdAt='%s'}",
                    id, content != null ? content.substring(0, Math.min(20, content.length())) : "null",
                    channel, createdAt);
        }
    }

    private static class QuerySpec {
        final String whereClause;
        final List<String> args;

        QuerySpec(String whereClause, List<String> args) {
            this.whereClause = whereClause;
            this.args = args;
        }
    }
}
