package com.termux.shared.markdown;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.text.TextPaint;
import android.text.style.RelativeSizeSpan;

import com.termux.shared.R;

import org.commonmark.node.Link;
import org.commonmark.node.Text;
import org.commonmark.parser.Parser;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 37)
public class MarkdownUtilsTest {
    @Test public void linkKeepsLiteralBracketsBackslashesAndUnbalancedParentheses() {
        String label = "Open [nested\\label]";
        String url = "https://example.com/a\\b(c(d";
        var parser = Parser.builder().build();
        var link = (Link) parser.parse(MarkdownUtils.getLinkMarkdownString(label, url))
            .getFirstChild().getFirstChild();
        assertEquals(url, link.getDestination());
        assertEquals(label, ((Text) link.getFirstChild()).getLiteral());

        link = (Link) parser.parse(MarkdownUtils.getLinkMarkdownString(null, url)).getFirstChild().getFirstChild();
        assertEquals(url, link.getDestination());
        assertNull(link.getFirstChild());
        assertEquals(label, MarkdownUtils.getLinkMarkdownString(label, null));
    }

    @Test public void recyclerFencedCodePreservesIndentationAndTrailingSpacesWithoutAddingALine() {
        String code = "    def foo():\n        return 42  \n";
        var markwon = MarkdownUtils.getRecyclerMarkwonBuilder(RuntimeEnvironment.getApplication());
        assertEquals(code.substring(0, code.length() - 1), markwon.toMarkdown("```python\n" + code + "```").toString());
    }

    @Test public void inlineCodeScalesWithTheNotificationTextSize() {
        Context context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            // The resource-free test needs an override for the Markdown color; no replacement constructor is public.
            @SuppressWarnings("deprecation")
            @Override public Resources getResources() {
                Resources base = super.getResources();
                return new Resources(base.getAssets(), base.getDisplayMetrics(), base.getConfiguration()) {
                    @Override public int getColor(int id, Theme theme) {
                        return id == R.color.background_markdown_code_inline ? 0xFFCCCCCC : super.getColor(id, theme);
                    }
                };
            }
        };
        var formatted = MarkdownUtils.getSpannedMarkdownText(context, "run `ls` now");
        RelativeSizeSpan[] spans = formatted.getSpans(0, formatted.length(), RelativeSizeSpan.class);
        assertEquals(1, spans.length);
        int codeOffset = formatted.toString().indexOf("ls");
        assertTrue(codeOffset >= 0);
        assertTrue(formatted.getSpanStart(spans[0]) <= codeOffset);
        assertTrue(formatted.getSpanEnd(spans[0]) >= codeOffset + 2);
        for (float baseSize : new float[]{24f, 72f}) {
            TextPaint paint = new TextPaint();
            paint.setTextSize(baseSize);
            spans[0].updateDrawState(paint);
            assertEquals(0.95f * baseSize, paint.getTextSize(), 0.001f);
        }
    }
}
