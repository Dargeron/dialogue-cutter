package org.dialoguecutter.cut;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Works out the encoding of a subtitle file. Chinese subtitles are still often GB18030, Big5 or
 * UTF-16, with nothing in the file to say so.
 */
public final class TextDecoder {
    public final String text;
    /** Name to show, such as "UTF-8" or "GB18030". */
    public final String encoding;

    private TextDecoder(String text, String encoding) {
        this.text = text;
        this.encoding = encoding;
    }

    /** Very common characters: simplified, traditional and shared, with Chinese punctuation. */
    private static final String COMMON =
            "的一是不了在人有我他这中大来上个国到说们为子和你地出道也时年得就那要下以生会自着去之过家学对可"
            + "她里后小么心多天而能好都然没日于起还发成事只作当想看文无开手用主行方又如前所本见经头面公同三已老从动两长"
            + "知民样现分将外但身些与高意进把法此实回二理美点月明其种声全工己话儿者向情部正名定女问力机给等几很业最间新"
            + "什打便位因重被走电四第门相次东政海口使教西再平真听世气信北少关并内加化由却代军产入先山五太水万市眼体别处"
            + "总才场师书比住员九笑性通目华报立马命张活难神数件安表原车白应路期叫死常提感金何更反合放做系计或司利受光王"
            + "果亲界及今京务制解各任至清物台象记边共风战干接它许八特觉望直服毛林题建南度统色字请交爱让认算论百吃义科怎"
            + "谁吧吗呢啊哦嗯嘿喂您谢快等走找懂错孩爸妈哥姐弟妹钱喜欢帮告诉"
            + "這來個國說們為時會著過學對裡後麼還發當無開見經頭長從動兩樣現將與進實種聲話兒問機給幾業間麽"
            + "門東電氣關產萬體別處總場師書員報馬張難數表車應親務計記邊戰許覺統請愛讓認論義誰嗎謝錯媽錢歡幫訴"
            + "，。？！、：；“”‘’《》（）…—　";
    private static final boolean[] IS_COMMON = new boolean[65536];

    static {
        for (int i = 0; i < COMMON.length(); i++) IS_COMMON[COMMON.charAt(i)] = true;
    }

    public static TextDecoder decode(byte[] b) {
        if (starts(b, 0xEF, 0xBB, 0xBF)) {
            return new TextDecoder(new String(b, 3, b.length - 3, StandardCharsets.UTF_8), "UTF-8");
        }
        if (starts(b, 0xFF, 0xFE)) {
            return new TextDecoder(new String(b, 2, b.length - 2, StandardCharsets.UTF_16LE), "UTF-16");
        }
        if (starts(b, 0xFE, 0xFF)) {
            return new TextDecoder(new String(b, 2, b.length - 2, StandardCharsets.UTF_16BE), "UTF-16");
        }
        // SRT is full of ASCII digits, so UTF-16 without a mark shows as zeros in every other byte.
        int evenZeros = 0;
        int oddZeros = 0;
        int limit = Math.min(b.length, 65536);
        for (int i = 0; i < limit; i++) {
            if (b[i] == 0) {
                if ((i & 1) == 0) evenZeros++; else oddZeros++;
            }
        }
        if (oddZeros > limit / 8 && oddZeros > evenZeros * 4) {
            return new TextDecoder(new String(b, StandardCharsets.UTF_16LE), "UTF-16");
        }
        if (evenZeros > limit / 8 && evenZeros > oddZeros * 4) {
            return new TextDecoder(new String(b, StandardCharsets.UTF_16BE), "UTF-16");
        }

        Attempt utf8 = attempt(b, StandardCharsets.UTF_8);
        // A few damaged bytes, or a file cut off in the middle of a character, is still UTF-8.
        if (utf8.text.endsWith("\uFFFD")) utf8.errors--;
        if (utf8.errors == 0 || utf8.errors * 50 < utf8.foreign) {
            return new TextDecoder(utf8.text, "UTF-8");
        }

        Attempt gb = attempt(b, "GB18030");
        Attempt big5 = attempt(b, "Big5");
        Attempt best = gb.score() >= big5.score() ? gb : big5;
        if (best.score() >= 0.25) {
            return new TextDecoder(best.text, best == gb ? "GB18030" : "Big5");
        }
        Attempt western = attempt(b, "windows-1252");
        return new TextDecoder(western.text, "Windows-1252");
    }

    private static boolean starts(byte[] b, int... mark) {
        if (b.length < mark.length) return false;
        for (int i = 0; i < mark.length; i++) if ((b[i] & 0xFF) != mark[i]) return false;
        return true;
    }

    private static final class Attempt {
        String text = "";
        int errors;
        int foreign;
        int common;

        /** Share of the non-ASCII characters that are everyday Chinese; errors count against it. */
        double score() {
            return foreign == 0 ? 0 : (common - 4.0 * errors) / foreign;
        }
    }

    private static Attempt attempt(byte[] b, String name) {
        try {
            return attempt(b, Charset.forName(name));
        } catch (IllegalArgumentException missing) {
            Attempt none = new Attempt();
            none.errors = 1;
            none.foreign = 1;
            return none;
        }
    }

    private static Attempt attempt(byte[] b, Charset charset) {
        Attempt a = new Attempt();
        try {
            a.text = charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE)
                    .onUnmappableCharacter(CodingErrorAction.REPLACE)
                    .decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException impossible) {
            a.text = new String(b, charset);
        }
        for (int i = 0; i < a.text.length(); i++) {
            char c = a.text.charAt(i);
            if (c < 128) continue;
            a.foreign++;
            if (c == '\uFFFD') a.errors++;
            else if (IS_COMMON[c]) a.common++;
        }
        return a;
    }
}
