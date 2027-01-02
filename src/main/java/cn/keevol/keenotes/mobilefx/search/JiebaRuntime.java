package cn.keevol.keenotes.mobilefx.search;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Isolates {@code com.huaban.analysis.jieba.*} inside a disposable child ClassLoader so its
 * ~100 MB static {@code WordDictionary} can be garbage-collected after an idle period without
 * changing tokenization results or breaking existing Lucene indexes.
 */
final class JiebaRuntime {
    static final long DEFAULT_IDLE_UNLOAD_MILLIS = TimeUnit.SECONDS.toMillis(60);
    static final JiebaRuntime SHARED = new JiebaRuntime(DEFAULT_IDLE_UNLOAD_MILLIS);

    private static final String JIEBA_PACKAGE = "com.huaban.analysis.jieba.";

    private final long idleUnloadMillis;
    private final Object lock = new Object();
    private final Object loadLock = new Object();
    private final ScheduledThreadPoolExecutor scheduler;

    private Session session;
    private int activeCalls;
    private long generation;
    private ScheduledFuture<?> unloadTask;

    JiebaRuntime(long idleUnloadMillis) {
        this.idleUnloadMillis = Math.max(0L, idleUnloadMillis);
        this.scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "jieba-idle-unloader");
            thread.setDaemon(true);
            return thread;
        });
        this.scheduler.setKeepAliveTime(5, TimeUnit.SECONDS);
        this.scheduler.allowCoreThreadTimeOut(true);
        this.scheduler.setRemoveOnCancelPolicy(true);
    }

    List<Token> tokenize(String text, JiebaAnalyzer.Mode mode) {
        if (text == null || text.isBlank()) return List.of();
        Session current = acquire();
        try {
            return current.process(text, mode);
        } finally {
            release();
        }
    }

    boolean isLoaded() {
        synchronized (lock) {
            return session != null;
        }
    }

    ClassLoader loadedClassLoader() {
        synchronized (lock) {
            return session == null ? null : session.loader;
        }
    }

    void unloadIfIdle() {
        synchronized (lock) {
            if (activeCalls == 0) {
                cancelScheduledUnloadLocked();
                generation++;
                session = null;
            }
        }
    }

    void shutdown() {
        unloadIfIdle();
        scheduler.shutdownNow();
    }

    private Session acquire() {
        synchronized (lock) {
            activeCalls++;
            cancelScheduledUnloadLocked();
            generation++;
            if (session != null) return session;
        }
        try {
            synchronized (loadLock) {
                synchronized (lock) {
                    if (session != null) return session;
                }
                Session created = Session.load(JiebaRuntime.class.getClassLoader());
                synchronized (lock) {
                    if (session == null) session = created;
                    return session;
                }
            }
        } catch (Throwable failure) {
            synchronized (lock) {
                activeCalls--;
                if (activeCalls == 0 && session != null) scheduleUnloadLocked();
            }
            throw failure;
        }
    }

    private void release() {
        synchronized (lock) {
            activeCalls--;
            if (activeCalls == 0 && session != null) {
                scheduleUnloadLocked();
            }
        }
    }

    private void scheduleUnloadLocked() {
        cancelScheduledUnloadLocked();
        long expectedGeneration = ++generation;
        if (idleUnloadMillis == 0L) {
            session = null;
            return;
        }
        if (scheduler.isShutdown()) return;
        unloadTask = scheduler.schedule(() -> {
            synchronized (lock) {
                if (generation == expectedGeneration && activeCalls == 0) {
                    session = null;
                    unloadTask = null;
                }
            }
        }, idleUnloadMillis, TimeUnit.MILLISECONDS);
    }

    private void cancelScheduledUnloadLocked() {
        if (unloadTask != null) {
            unloadTask.cancel(false);
            unloadTask = null;
        }
    }

    record Token(String word, int startOffset, int endOffset) { }

    private static final class Session {
        final ClassLoader loader;
        private final Object segmenter;
        private final Object indexMode;
        private final Object searchMode;
        private final Method processMethod;
        private final Field wordField;
        private final Field startOffsetField;
        private final Field endOffsetField;

        private Session(ClassLoader loader, Object segmenter, Object indexMode, Object searchMode,
                        Method processMethod, Field wordField, Field startOffsetField, Field endOffsetField) {
            this.loader = loader;
            this.segmenter = segmenter;
            this.indexMode = indexMode;
            this.searchMode = searchMode;
            this.processMethod = processMethod;
            this.wordField = wordField;
            this.startOffsetField = startOffsetField;
            this.endOffsetField = endOffsetField;
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        static Session load(ClassLoader parent) {
            JiebaClassLoader loader = new JiebaClassLoader(parent);
            try {
                Class<?> segmenterClass = loader.loadClass("com.huaban.analysis.jieba.JiebaSegmenter");
                Class<?> segModeClass = loader.loadClass("com.huaban.analysis.jieba.JiebaSegmenter$SegMode");
                Class<?> segTokenClass = loader.loadClass("com.huaban.analysis.jieba.SegToken");
                Object segmenter = segmenterClass.getConstructor().newInstance();
                Object indexMode = Enum.valueOf((Class<? extends Enum>) segModeClass, "INDEX");
                Object searchMode = Enum.valueOf((Class<? extends Enum>) segModeClass, "SEARCH");
                Method processMethod = segmenterClass.getMethod("process", String.class, segModeClass);
                Field wordField = segTokenClass.getField("word");
                Field startOffsetField = segTokenClass.getField("startOffset");
                Field endOffsetField = segTokenClass.getField("endOffset");
                return new Session(loader, segmenter, indexMode, searchMode,
                        processMethod, wordField, startOffsetField, endOffsetField);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Failed to initialize isolated Jieba runtime", e);
            }
        }

        List<Token> process(String text, JiebaAnalyzer.Mode mode) {
            try {
                Object segMode = mode == JiebaAnalyzer.Mode.SEARCH ? searchMode : indexMode;
                List<?> raw = (List<?>) processMethod.invoke(segmenter, text, segMode);
                if (raw == null || raw.isEmpty()) return List.of();
                List<Token> tokens = new ArrayList<>(raw.size());
                for (Object item : raw) {
                    String word = (String) wordField.get(item);
                    int start = startOffsetField.getInt(item);
                    int end = endOffsetField.getInt(item);
                    tokens.add(new Token(word, start, end));
                }
                return tokens;
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException runtime) throw runtime;
                throw new IllegalStateException("Jieba tokenization failed", cause);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("Jieba tokenization failed", e);
            }
        }
    }

    /** Parent-last loader restricted strictly to com.huaban.analysis.jieba.* classes. */
    private static final class JiebaClassLoader extends ClassLoader {
        JiebaClassLoader(ClassLoader parent) {
            super(parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith(JIEBA_PACKAGE)) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    loaded = defineJiebaClass(name);
                }
                if (resolve) resolveClass(loaded);
                return loaded;
            }
        }

        private Class<?> defineJiebaClass(String name) throws ClassNotFoundException {
            String resource = name.replace('.', '/') + ".class";
            ClassLoader parent = getParent();
            try (InputStream stream = parent.getResourceAsStream(resource)) {
                if (stream == null) throw new ClassNotFoundException(name);
                byte[] bytes = stream.readAllBytes();
                return defineClass(name, bytes, 0, bytes.length);
            } catch (IOException e) {
                throw new ClassNotFoundException(name, e);
            }
        }
    }
}
