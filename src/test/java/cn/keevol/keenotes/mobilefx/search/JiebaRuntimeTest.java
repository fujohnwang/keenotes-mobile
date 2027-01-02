package cn.keevol.keenotes.mobilefx.search;

import org.junit.Test;

import java.lang.ref.WeakReference;
import java.util.List;

import static org.junit.Assert.*;

public class JiebaRuntimeTest {

    @Test
    public void unloadsIsolatedClassLoaderAfterIdleAndReloadsOnDemand() throws Exception {
        JiebaRuntime runtime = new JiebaRuntime(150);
        try {
            assertTrue(runtime.tokenize("   ", JiebaAnalyzer.Mode.INDEX).isEmpty());
            assertFalse("Blank input must not load Jieba dictionary", runtime.isLoaded());

            List<JiebaRuntime.Token> first = runtime.tokenize("本地混合搜索系统", JiebaAnalyzer.Mode.INDEX);
            assertFalse(first.isEmpty());
            assertTrue(runtime.isLoaded());
            WeakReference<ClassLoader> loaderRef = new WeakReference<>(runtime.loadedClassLoader());
            assertNotNull(loaderRef.get());

            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (runtime.isLoaded() && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertFalse("Jieba runtime must drop its strong reference after idle TTL", runtime.isLoaded());

            for (int i = 0; i < 20 && loaderRef.get() != null; i++) {
                System.gc();
                Thread.sleep(50);
            }
            assertNull("Isolated Jieba ClassLoader must be garbage-collectable once unloaded", loaderRef.get());

            List<JiebaRuntime.Token> reloaded = runtime.tokenize("本地混合搜索系统", JiebaAnalyzer.Mode.INDEX);
            assertEquals("Tokenization after reload must stay identical", first, reloaded);
            assertTrue(runtime.isLoaded());
            assertFalse(runtime.tokenize("本地混合搜索系统", JiebaAnalyzer.Mode.SEARCH).isEmpty());
        } finally {
            runtime.shutdown();
        }
    }
}
