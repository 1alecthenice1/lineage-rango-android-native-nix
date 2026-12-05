package lineage.rango.artfeed;

import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The light Markdown Claude is asked for (art-ask's system prompt): ### headings, "- " lists,
 *  **bold**, *italic*. Anything else stays plain text — nothing is interpreted as HTML. */
final class Md {
    private static final Pattern INLINE = Pattern.compile("\\*\\*(.+?)\\*\\*|(?<![*\\w])\\*(?!\\s)(.+?)(?<!\\s)\\*(?![*\\w])");

    private Md() { }

    static CharSequence render(String md, int headingColor) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        String[] lines = md.split("\n", -1);
        for (int n = 0; n < lines.length; n++) {
            String line = lines[n];
            int start = out.length();
            if (line.startsWith("#")) {
                String h = line.replaceFirst("^#{1,6}\\s*", "");
                inline(out, h);
                out.setSpan(new StyleSpan(Typeface.BOLD), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new RelativeSizeSpan(1.08f), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new ForegroundColorSpan(headingColor), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (line.matches("^\\s*[-*] .*")) {
                int indent = line.indexOf(line.trim().charAt(0));
                out.append("  ".repeat(Math.min(indent / 2, 3))).append("• ");
                inline(out, line.trim().substring(2));
            } else {
                inline(out, line);
            }
            if (n < lines.length - 1) out.append('\n');
        }
        return out;
    }

    private static void inline(SpannableStringBuilder out, String s) {
        Matcher m = INLINE.matcher(s);
        int last = 0;
        while (m.find()) {
            out.append(s, last, m.start());
            int a = out.length();
            boolean bold = m.group(1) != null;
            out.append(bold ? m.group(1) : m.group(2));
            out.setSpan(new StyleSpan(bold ? Typeface.BOLD : Typeface.ITALIC), a, out.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            last = m.end();
        }
        out.append(s, last, s.length());
    }
}
