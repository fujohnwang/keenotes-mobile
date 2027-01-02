package cn.keevol.keenotes.mobilefx.search;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.*;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Blocking operations. The desktop facade schedules every call off the JavaFX application thread. */
public final class LocalSearchEngine implements AutoCloseable {
    private static final int RESULT_LIMIT = 100;
    private final SearchStore store;
    private final EmbeddingClient embeddings;
    private final Path root;
    private final Function<String, String> credentials;
    private final Map<String, Handle> families = new HashMap<>();
    private final Set<String> building = ConcurrentHashMap.newKeySet();
    private final ObjectMapper json = new ObjectMapper();
    private static final long CLEANUP_RETRY_BACKOFF_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
    private String epoch;
    private volatile boolean cleanupPending;
    private volatile long nextCleanupRetryNanos;
    private volatile boolean closed;
    private volatile EmbeddingConfig desired = EmbeddingConfig.disabled();
    private volatile EmbeddingConfig activeVector;

    public LocalSearchEngine(Path database, EmbeddingClient embeddings) throws SQLException, IOException {
        this(database, embeddings, profile -> "");
    }

    public LocalSearchEngine(Path database, EmbeddingClient embeddings, Function<String, String> credentials) throws SQLException, IOException {
        this.store = new SearchStore(database);
        this.embeddings = embeddings;
        this.credentials = credentials;
        this.root = database.toAbsolutePath().getParent().resolve("search");
        try {
            this.epoch = store.epoch();
            loadActiveConfig();
            cleanupRetiredEpochs();
        } catch (Throwable failure) {
            try { this.store.close(); }
            catch (Throwable closeError) { failure.addSuppressed(closeError); }
            throw failure;
        }
    }

    private void loadActiveConfig() throws SQLException, IOException {
        String config = store.meta("active.vector");
        activeVector = config == null ? null : json.readValue(config, EmbeddingConfig.class);
        if (activeVector != null) activeVector = new EmbeddingConfig(true, activeVector.baseUrl(), activeVector.model(),
                credentials.apply(activeVector.profile()), activeVector.documentPrefix(), activeVector.queryPrefix());
    }

    private synchronized Handle family(String name, String profile) throws SQLException, IOException {
        ensureCurrent();
        return familyForCurrentEpoch(name, profile);
    }

    private synchronized Handle familyForCurrentEpoch(String name, String profile) throws SQLException, IOException {
        String key = name + "/" + profile;
        Handle handle = families.get(key);
        if (handle == null) {
            Path path = root.resolve(epoch).resolve(key);
            handle = new Handle(new IndexFamily(path, store.meta("base." + name + "." + profile)), epoch, path);
            families.put(key, handle);
        }
        return handle;
    }

    private synchronized String ensureCurrent() throws SQLException, IOException {
        if (closed) throw new IllegalStateException("Search is closed");
        String current = store.epoch();
        if (!current.equals(epoch)) {
            for (Handle h : families.values()) h.index().close();
            families.clear(); epoch = current;
            loadActiveConfig();
            store.configure(desired, activeVector == null ? null : activeVector.profile());
            cleanupPending = true;
            cleanupRetiredEpochs();
        }
        return epoch;
    }

    public synchronized void configure(EmbeddingConfig config) throws SQLException, IOException {
        ensureCurrent();
        desired = config;
        if (activeVector != null && activeVector.profile().equals(config.profile())) activeVector = config;
        store.configure(config, activeVector == null ? null : activeVector.profile());
    }

    private static final int KEYWORD_BATCH_LIMIT = 64;
    private static final int VECTOR_BATCH_LIMIT = 4;

    public void drainKeywords() throws SQLException, IOException {
        Handle handle = family(SearchStore.KEYWORD, SearchStore.KEYWORD_PROFILE);
        drainKeywords(handle);
    }

    private int drainKeywords(Handle handle) throws SQLException, IOException {
        List<SearchStore.Work> jobs = store.pending(SearchStore.KEYWORD, SearchStore.KEYWORD_PROFILE, KEYWORD_BATCH_LIMIT);
        if (!jobs.isEmpty()) {
            if (!handle.epoch().equals(store.epoch())) return 0;
            List<IndexFamily.Entry> entries = new ArrayList<>();
            for (SearchStore.Work job : jobs) if (store.current(handle.epoch(), job)) {
                if (!handle.index().contains(job.id(), job.hash())) entries.add(new IndexFamily.Entry(job, null));
                else store.completed(handle.epoch(), SearchStore.KEYWORD, SearchStore.KEYWORD_PROFILE, job);
            }
            if (!entries.isEmpty()) {
                try {
                    handle.index().apply(entries);
                    for (IndexFamily.Entry entry : entries)
                        store.completed(handle.epoch(), SearchStore.KEYWORD, SearchStore.KEYWORD_PROFILE, entry.work());
                } catch (IOException | IllegalArgumentException batchFailure) {
                    // Isolate a malformed note without losing the rest of a committed sync batch.
                    for (IndexFamily.Entry entry : entries) try {
                        handle.index().apply(List.of(entry));
                        store.completed(handle.epoch(), SearchStore.KEYWORD, SearchStore.KEYWORD_PROFILE, entry.work());
                    } catch (IOException | IllegalArgumentException e) {
                        store.failed(handle.epoch(), SearchStore.KEYWORD, SearchStore.KEYWORD_PROFILE, entry.work(), safeError(e));
                    }
                }
                cleanupRetiredEpochs();
            }
        } else if (cleanupPending && building.isEmpty() && System.nanoTime() >= nextCleanupRetryNanos) {
            cleanupRetiredEpochs();
        }
        return jobs.size();
    }

    public KeywordMaintenance maintainKeywords(EmbeddingConfig config) throws SQLException, IOException {
        Handle handle = family(SearchStore.KEYWORD, SearchStore.KEYWORD_PROFILE);
        int drained = drainKeywords(handle);
        Status snapshot = statusForCurrentEpoch(handle, config);
        long nextDelay = -1L;
        if (drained >= KEYWORD_BATCH_LIMIT) {
            nextDelay = 0L;
        } else if (snapshot.keywords().pending() > snapshot.keywords().failed()) {
            Long retryAt = store.nextRetryAt(SearchStore.KEYWORD, SearchStore.KEYWORD_PROFILE);
            if (retryAt != null) {
                nextDelay = Math.max(50L, retryAt - System.currentTimeMillis());
            }
        }
        if (cleanupPending && building.isEmpty()) {
            long cleanupDelay = Math.max(50L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                    Math.max(0L, nextCleanupRetryNanos - System.nanoTime())));
            nextDelay = nextDelay < 0 ? cleanupDelay : Math.min(nextDelay, cleanupDelay);
        }
        return new KeywordMaintenance(snapshot, nextDelay);
    }

    private void writeVector(Handle handle, EmbeddingConfig config, SearchStore.Work job) throws SQLException, IOException {
        if (!handle.index().contains(job.id(), job.hash())) {
            float[] vector = job.eligible() ? embeddings.embedDocuments(config, List.of(job.body())).getFirst() : null;
            if (!allowed(config) || !store.current(handle.epoch(), job)) return;
            handle.index().apply(List.of(new IndexFamily.Entry(job, vector)));
        }
        store.completed(handle.epoch(), SearchStore.VECTOR, config.profile(), job);
    }

    public void drainVectors(EmbeddingConfig config) throws SQLException, IOException {
        maintainVectors(config);
    }

    public VectorMaintenance maintainVectors(EmbeddingConfig config) throws SQLException, IOException {
        if (!config.usable() || !desired.usable()) return new VectorMaintenance(false, -1L);
        int primaryDrained = drainVectorProfile(config);
        int previousDrained = 0;
        EmbeddingConfig previous = activeVector;
        boolean drainPrevious = previous != null && !previous.profile().equals(config.profile()) && desired.usable();
        if (drainPrevious) previousDrained = drainVectorProfile(previous);
        boolean changed = primaryDrained > 0 || previousDrained > 0;
        long nextDelay = -1L;
        if (primaryDrained >= VECTOR_BATCH_LIMIT || previousDrained >= VECTOR_BATCH_LIMIT) {
            nextDelay = 0L;
        } else {
            Long retryAt = store.nextRetryAt(SearchStore.VECTOR, config.profile());
            if (drainPrevious) {
                Long prevRetryAt = store.nextRetryAt(SearchStore.VECTOR, previous.profile());
                if (prevRetryAt != null && (retryAt == null || prevRetryAt < retryAt)) retryAt = prevRetryAt;
            }
            if (retryAt != null) {
                nextDelay = Math.max(50L, retryAt - System.currentTimeMillis());
            }
        }
        return new VectorMaintenance(changed, nextDelay);
    }

    private int drainVectorProfile(EmbeddingConfig config) throws SQLException, IOException {
        Handle handle = family(SearchStore.VECTOR, config.profile());
        List<SearchStore.Work> jobs = store.pending(SearchStore.VECTOR, config.profile(), VECTOR_BATCH_LIMIT);
        int processed = 0;
        for (SearchStore.Work job : jobs) {
            if (!allowed(config) || !store.current(handle.epoch(), job)) return processed;
            processed++;
            try {
                writeVector(handle, config, job);
            } catch (IOException | IllegalArgumentException e) {
                store.failed(handle.epoch(), SearchStore.VECTOR, config.profile(), job, safeError(e));
            }
        }
        return processed;
    }

    private boolean allowed(EmbeddingConfig config) {
        EmbeddingConfig selected = desired;
        EmbeddingConfig active = activeVector;
        return !closed && selected.usable() && (selected.profile().equals(config.profile())
                || active != null && active.profile().equals(config.profile()));
    }

    public void rebuildKeywords(BooleanSupplier cancelled, BiConsumer<Integer, Integer> progress) throws Exception {
        rebuild(SearchStore.KEYWORD, SearchStore.KEYWORD_PROFILE, null, cancelled, progress);
    }

    public void rebuildVectors(EmbeddingConfig config, BooleanSupplier cancelled, BiConsumer<Integer, Integer> progress) throws Exception {
        if (!config.usable()) throw new IllegalStateException("Enable and configure the embedding provider first");
        rebuild(SearchStore.VECTOR, config.profile(), config, cancelled, progress);
    }

    private void rebuild(String family, String profile, EmbeddingConfig config, BooleanSupplier cancelled,
                         BiConsumer<Integer, Integer> progress) throws Exception {
        String key = family + "/" + profile;
        if (!building.add(key)) throw new IllegalStateException("A rebuild is already running");
        try {
            Handle handle = family(family, profile);
            SearchStore.Build build = store.beginBuild(family, profile);
            Path path = handle.path().resolve(build.id());
            Map<Long, String> expected = new HashMap<>();
            Map<Long, String> snapshotHashes = new HashMap<>();
            int done = 0;
            progress.accept(0, build.total());
            try (IndexFamily.Builder writer = new IndexFamily.Builder(path)) {
                long after = Long.MIN_VALUE;
                List<SearchStore.Work> page;
                while (!(page = store.page(build, after)).isEmpty()) {
                    checkBuild(build, config, cancelled);
                    for (SearchStore.Work note : page) {
                        checkBuildCancellation(config, cancelled);
                        snapshotHashes.put(note.id(), note.hash());
                        if (note.eligible()) {
                            float[] vector = null;
                            if (config != null) {
                                vector = writer.vector(note.id(), note.hash());
                                if (vector == null) vector = handle.index().vector(note.id(), note.hash());
                                if (vector == null) {
                                    checkBuild(build, config, cancelled);
                                    vector = embeddings.embedDocuments(config, List.of(note.body())).getFirst();
                                }
                            }
                            checkBuildCancellation(config, cancelled);
                            writer.add(new IndexFamily.Entry(note, vector));
                            expected.put(note.id(), note.hash());
                        }
                        after = note.id();
                        progress.accept(++done, build.total());
                    }
                    writer.checkpoint();
                }
                if (done != build.total()) throw new IOException("Rebuild snapshot changed");
                writer.validate(expected);
            }
            checkBuild(build, config, cancelled);
            // Model migration is separate from the fixed Base snapshot: fill a fixed sample of
            // the previous visible Delta, then guard cutover. If it advanced again, retain the old
            // view and let the user resume after candidate incremental indexing catches up.
            EmbeddingConfig previousConfig = activeVector;
            Handle previous = config != null && previousConfig != null && !previousConfig.profile().equals(profile)
                    ? family(SearchStore.VECTOR, previousConfig.profile()) : null;
            if (previous != null) {
                for (var entry : previous.index().visibleHashes().entrySet()) {
                    if (covered(handle, expected, entry)) continue;
                    checkBuild(build, config, cancelled);
                    SearchStore.Work work = store.currentWork(entry.getKey());
                    if (work != null) writeVector(handle, config, work);
                }
            }
            synchronized (this) {
                checkBuild(build, config, cancelled);
                synchronized (previous == null ? handle.index() : previous.index()) {
                    synchronized (handle.index()) {
                        if (previous != null && previous.index().visibleHashes().entrySet().stream()
                                .anyMatch(entry -> !covered(handle, expected, entry)))
                            throw new IOException("Candidate semantic Delta is not ready; resume rebuild after incremental indexing catches up");
                        String publicConfig = config == null ? null : json.writeValueAsString(new EmbeddingConfig(true,
                                config.baseUrl(), config.model(), "", config.documentPrefix(), config.queryPrefix()));
                        store.publish(build, family, profile, publicConfig);
                        handle.index().installBase(path);
                        if (config != null) activeVector = config;
                        handle.index().removeSupersededDelta(snapshotHashes, store);
                        handle.index().cleanCoveredDelta();
                    }
                }
            }
            cleanupBases(handle.path(), build.id());
        } finally {
            building.remove(key);
            if (cleanupPending && building.isEmpty()) {
                try { cleanupRetiredEpochs(); }
                catch (IOException | RuntimeException ignored) { }
            }
        }
    }

    private static boolean covered(Handle handle, Map<Long, String> expected, Map.Entry<Long, String> note) {
        return note.getValue().equals(expected.get(note.getKey())) || handle.index().contains(note.getKey(), note.getValue());
    }

    private synchronized void cleanupRetiredEpochs() throws IOException {
        if (!building.isEmpty()) {
            cleanupPending = true;
            return;
        }
        cleanupPending = false;
        nextCleanupRetryNanos = 0;
        if (!Files.isDirectory(root)) return;
        try (var dirs = Files.list(root)) {
            for (Path dir : dirs.toList()) {
                String name = dir.getFileName().toString();
                if (!name.equals(epoch) && name.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) deleteTree(dir);
            }
        } catch (IOException | RuntimeException e) {
            cleanupPending = true;
            nextCleanupRetryNanos = System.nanoTime() + CLEANUP_RETRY_BACKOFF_NANOS;
            throw e;
        }
    }

    private static void deleteTree(Path directory) throws IOException {
        try (var files = Files.walk(directory)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
        }
    }

    private void checkBuild(SearchStore.Build build, EmbeddingConfig config, BooleanSupplier cancelled) throws SQLException {
        checkBuildCancellation(config, cancelled);
        if (!build.epoch().equals(store.epoch())) throw new CancellationException();
    }

    private void checkBuildCancellation(EmbeddingConfig config, BooleanSupplier cancelled) {
        if (closed || cancelled.getAsBoolean()
                || config != null && (!desired.usable() || !desired.profile().equals(config.profile()))) throw new CancellationException();
    }

    private static void cleanupBases(Path parent, String active) throws IOException {
        try (var dirs = Files.list(parent)) {
            for (Path dir : dirs.filter(p -> p.getFileName().toString().startsWith("base-") && !p.getFileName().toString().equals(active)).toList()) {
                deleteTree(dir);
            }
        }
    }

    public SearchResult search(String query, EmbeddingConfig config) throws SQLException, IOException {
        return search(query, config, new SearchCancellation());
    }

    public SearchResult search(String query, EmbeddingConfig config, SearchCancellation cancellation) throws SQLException, IOException {
        return search(query, config, cancellation, null);
    }

    @FunctionalInterface
    public interface SearchPreview {
        void accept(SearchResult result) throws SQLException;
    }

    public SearchResult search(String query, EmbeddingConfig config, SearchCancellation cancellation, SearchPreview preview)
            throws SQLException, IOException {
        cancellation.check();
        if (query == null || query.isBlank()) return new SearchResult(List.of(), Set.of(), Set.of(), Set.of(), false, "");
        String searchEpoch = ensureCurrent();
        List<Long> wildcards = store.wildcards(query, RESULT_LIMIT);
        cancellation.check();
        if (wildcards.size() == RESULT_LIMIT) {
            return rankedResult(searchEpoch, wildcards, List.of(), List.of(), false, "");
        }
        Handle keyword = family(SearchStore.KEYWORD, SearchStore.KEYWORD_PROFILE);
        List<Long> keywords = keyword.index().keywords(query, RESULT_LIMIT);
        List<Long> vectors = List.of();
        boolean partial = !keyword.index().hasBase();
        String message = "";
        if (config.usable() && desired.usable()) {
            if (preview != null) {
                preview.accept(rankedResult(searchEpoch, wildcards, keywords, List.of(), partial, ""));
                cancellation.check();
            }
            EmbeddingConfig active = activeVector;
            EmbeddingConfig queryConfig = active == null || active.profile().equals(config.profile()) ? config : active;
            try {
                Handle vector = family(SearchStore.VECTOR, queryConfig.profile());
                partial |= !vector.index().hasBase();
                if (vector.index().count() > 0) {
                    float[] queryVector = embeddings.embedQuery(queryConfig, query, cancellation);
                    if (allowed(queryConfig)) {
                        vectors = vector.index().vectors(queryVector, RESULT_LIMIT);
                    }
                } else message = "No semantic index yet; showing wildcard and keyword matches.";
                if (!queryConfig.profile().equals(config.profile())) message = "Using the previous embedding model until the new index is rebuilt.";
            } catch (IOException | IllegalArgumentException e) {
                message = "Semantic search unavailable; showing wildcard and keyword matches. " + safeError(e);
            }
        }
        cancellation.check();
        return rankedResult(searchEpoch, wildcards, keywords, vectors, partial, message);
    }

    private SearchResult rankedResult(String searchEpoch, List<Long> wildcards, List<Long> keywords,
                                      List<Long> vectors, boolean partial, String message) throws SQLException {
        List<Long> ranked = new ArrayList<>(wildcards);
        Set<Long> wildcardIds = Set.copyOf(wildcards);
        if (!keywords.isEmpty() || !vectors.isEmpty()) {
            var scores = supplementalScores(keywords, vectors);
            scores.keySet().removeAll(wildcardIds);
            ranked.addAll(store.rank(scores, RESULT_LIMIT - wildcards.size()));
        }
        if (!searchEpoch.equals(store.epoch())) return new SearchResult(List.of(), Set.of(), Set.of(), Set.of(), true, "Search data changed. Search again.");
        return new SearchResult(ranked, wildcardIds, Set.copyOf(keywords), Set.copyOf(vectors), partial, message);
    }

    static Map<Long, Double> supplementalScores(List<Long> keywords, List<Long> vectors) {
        Map<Long, Double> scores = new HashMap<>();
        // Weighted reciprocal rank fusion (k=60) for the supplemental results.
        addScores(scores, keywords, 2.0);
        addScores(scores, vectors, 1.0);
        return scores;
    }

    private static void addScores(Map<Long, Double> scores, List<Long> branch, double weight) {
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < branch.size(); i++)
            if (seen.add(branch.get(i))) scores.merge(branch.get(i), weight / (61 + i), Double::sum);
    }

    public Status status(EmbeddingConfig config) throws SQLException, IOException {
        Handle keywords = family(SearchStore.KEYWORD, SearchStore.KEYWORD_PROFILE);
        return statusForCurrentEpoch(keywords, config);
    }

    private Status statusForCurrentEpoch(Handle keywords, EmbeddingConfig config) throws SQLException, IOException {
        int[] kw = store.pendingCounts(SearchStore.KEYWORD, SearchStore.KEYWORD_PROFILE);
        int[] vec = config.configured() ? store.pendingCounts(SearchStore.VECTOR, config.profile()) : new int[]{0, 0};
        IndexFamily vector = config.usable() ? familyForCurrentEpoch(SearchStore.VECTOR, config.profile()).index() : null;
        return new Status(layer(keywords.index(), kw), layer(vector, vec));
    }

    private static Layer layer(IndexFamily index, int[] pending) {
        return index == null ? new Layer(0, 0, pending[0], pending[1], false)
                : new Layer(index.baseCount(), index.deltaCount(), pending[0], pending[1], index.hasBase());
    }

    public void retryKeywordFailures() throws SQLException { store.retryFailures(SearchStore.KEYWORD); }
    public void retryVectorFailures() throws SQLException { store.retryFailures(SearchStore.VECTOR); }
    public static String safeError(Exception e) { return e instanceof OpenAiEmbeddingClient.ProviderException ? e.getMessage() : e.getClass().getSimpleName(); }

    @Override public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        try { for (Handle handle : families.values()) handle.index().close(); }
        finally {
            try { embeddings.close(); }
            finally {
                try { store.close(); }
                finally { JiebaRuntime.SHARED.unloadIfIdle(); }
            }
        }
    }

    private record Handle(IndexFamily index, String epoch, Path path) { }
    public record SearchResult(List<Long> ids, Set<Long> wildcardIds, Set<Long> keywordIds, Set<Long> semanticIds, boolean partial, String message) { }
    /** Base is the fixed historical snapshot; Delta is everything indexed since it was built. */
    public record Layer(int base, int delta, int pending, int failed, boolean built) { }
    public record Status(Layer keywords, Layer vectors) { }
    public record KeywordMaintenance(Status status, long nextDelayMillis) { }
    public record VectorMaintenance(boolean changed, long nextDelayMillis) { }
}
