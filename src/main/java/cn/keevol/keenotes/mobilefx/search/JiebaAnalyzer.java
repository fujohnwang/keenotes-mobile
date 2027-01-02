package cn.keevol.keenotes.mobilefx.search;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.LowerCaseFilter;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.OffsetAttribute;
import org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute;

import java.io.IOException;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;

/** One TokenStream per thread; dictionary loading, idle unloading, and tokenization happen off the FX thread. */
final class JiebaAnalyzer extends Analyzer {
    enum Mode { INDEX, SEARCH }

    private final Mode mode;
    private final JiebaRuntime runtime;

    JiebaAnalyzer() { this(Mode.INDEX, JiebaRuntime.SHARED); }
    JiebaAnalyzer(Mode mode) { this(mode, JiebaRuntime.SHARED); }
    JiebaAnalyzer(Mode mode, JiebaRuntime runtime) {
        this.mode = mode;
        this.runtime = runtime;
    }

    @Override protected TokenStreamComponents createComponents(String fieldName) {
        Tokenizer tokenizer = new Tokenizer() {
            private final CharTermAttribute term = addAttribute(CharTermAttribute.class);
            private final OffsetAttribute offsets = addAttribute(OffsetAttribute.class);
            private final PositionIncrementAttribute position = addAttribute(PositionIncrementAttribute.class);
            private Iterator<JiebaRuntime.Token> tokens = List.<JiebaRuntime.Token>of().iterator();
            private int length;
            private int previousStart;

            @Override public void reset() throws IOException {
                super.reset();
                StringBuilder text = new StringBuilder();
                char[] chars = new char[2048];
                int count;
                while ((count = input.read(chars)) != -1) text.append(chars, 0, count);
                length = text.length();
                // Java jieba's INDEX mode emits subwords before the full word. Lucene requires
                // monotonic offsets; tokens sharing a start occupy the same position.
                tokens = runtime.tokenize(text.toString(), mode).stream()
                        .sorted(Comparator.comparingInt(JiebaRuntime.Token::startOffset)
                                .thenComparingInt(JiebaRuntime.Token::endOffset)).iterator();
                previousStart = -1;
            }

            @Override public boolean incrementToken() {
                while (tokens.hasNext()) {
                    JiebaRuntime.Token token = tokens.next();
                    if (token.word().isBlank()) continue;
                    clearAttributes();
                    term.append(token.word());
                    offsets.setOffset(correctOffset(token.startOffset()), correctOffset(token.endOffset()));
                    position.setPositionIncrement(token.startOffset() == previousStart ? 0 : 1);
                    previousStart = token.startOffset();
                    return true;
                }
                return false;
            }

            @Override public void end() throws IOException {
                super.end();
                offsets.setOffset(correctOffset(length), correctOffset(length));
            }
        };
        return new TokenStreamComponents(tokenizer, new LowerCaseFilter(tokenizer));
    }
}
