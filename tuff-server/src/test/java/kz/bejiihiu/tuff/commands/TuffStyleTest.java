package kz.bejiihiu.tuff.commands;

import java.util.List;
import kz.bejiihiu.tuff.async.gen.ChunkGenReport;
import kz.bejiihiu.tuff.async.gen.ChunkGenStats;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The shared style: the palette, the threshold cut-offs and the promise that painting a report never
 * changes the words the console reads.
 */
class TuffStyleTest {

    @Test
    void thePaletteIsTheFoliaServerHealthOne() {
        assertEquals(TextColor.color(79, 164, 240), TuffStyle.HEADER);
        assertEquals(TextColor.color(48, 145, 237), TuffStyle.PRIMARY);
        assertEquals(TextColor.color(104, 177, 240), TuffStyle.SECONDARY);
        assertEquals(TextColor.color(145, 198, 243), TuffStyle.INFORMATION);
        assertEquals(TextColor.color(33, 97, 188), TuffStyle.LIST);
        assertEquals(NamedTextColor.GREEN, TuffStyle.OK);
        assertEquals(NamedTextColor.YELLOW, TuffStyle.WARN);
        assertEquals(NamedTextColor.RED, TuffStyle.BAD);
    }

    @Test
    void theBandsUseTheFoliaCommandCutOffs() {
        assertEquals(TuffStyle.Band.OK, TuffStyle.tpsBand(20.0d));
        assertEquals(TuffStyle.Band.OK, TuffStyle.tpsBand(18.0d), "18 tps is the end of the healthy piece");
        assertEquals(TuffStyle.Band.WARN, TuffStyle.tpsBand(17.9d));
        assertEquals(TuffStyle.Band.WARN, TuffStyle.tpsBand(15.0d), "15 tps is the end of the warn piece");
        assertEquals(TuffStyle.Band.BAD, TuffStyle.tpsBand(14.9d));

        assertEquals(TuffStyle.Band.OK, TuffStyle.msptBand(15.0d), "15 ms is the end of the healthy piece");
        assertEquals(TuffStyle.Band.WARN, TuffStyle.msptBand(15.1d));
        assertEquals(TuffStyle.Band.WARN, TuffStyle.msptBand(25.0d), "25 ms is the end of the warn piece");
        assertEquals(TuffStyle.Band.BAD, TuffStyle.msptBand(25.1d));

        assertEquals(TuffStyle.Band.OK, TuffStyle.utilisationBand(0.30d));
        assertEquals(TuffStyle.Band.WARN, TuffStyle.utilisationBand(0.50d));
        assertEquals(TuffStyle.Band.BAD, TuffStyle.utilisationBand(0.51d));
    }

    @Test
    void theGradientBehavesLikeTheFoliaOne() {
        final TextColor healthy = TuffStyle.tps(20.0d);
        assertTrue(healthy.green() > healthy.red(), "20 tps is on the green end: " + healthy);

        final TextColor low = TuffStyle.tps(5.0d);
        assertTrue(low.red() > low.green(), "5 tps is on the red end: " + low);

        final TextColor fast = TuffStyle.mspt(10.0d);
        assertTrue(fast.green() > fast.red(), "10 ms is on the green end: " + fast);

        final TextColor slow = TuffStyle.mspt(40.0d);
        assertTrue(slow.red() > slow.green(), "40 ms is on the red end: " + slow);

        assertEquals(TuffStyle.utilisation(0.40d), TuffStyle.mspt(20.0d),
            "utilisation is mspt at 20 tps, exactly like the Folia helper");
    }

    @Test
    void aTitleLooksLikeAReportAndANoticeStaysMuted() {
        final Component title = TuffStyle.title("Tuff compute: running");
        assertEquals(TuffStyle.HEADER, title.color());
        assertTrue(title.hasDecoration(TextDecoration.BOLD));

        final Component notice = TuffStyle.title("The engine has not been initialized yet.");
        assertEquals(TuffStyle.SECONDARY, notice.color());
    }

    @Test
    void aKeyLineSplitsIntoTheLabelAndTheValue() {
        final Component line = TuffStyle.line("  workers: 2 live (1 busy, 1 idle)");

        assertEquals("  workers: 2 live (1 busy, 1 idle)", plain(line));
        assertEquals(TuffStyle.PRIMARY, find(line, "workers: ").color());
        assertEquals(TuffStyle.INFORMATION, find(line, "2 live").color());
    }

    @Test
    void aSectionEndsWithAColonAndIsBold() {
        final Component section = TuffStyle.line("  problems (1):");

        assertEquals("  problems (1):", plain(section));
        assertEquals(TuffStyle.HEADER, section.color());
        assertTrue(section.hasDecoration(TextDecoration.BOLD));
    }

    @Test
    void measurementsInsideProseArePaintedByTheirOwnThreshold() {
        final Component line = TuffStyle.line("regions 12 / avg MSPT 4.2 ms / min TPS 19.4 / lag 8%");

        assertEquals("regions 12 / avg MSPT 4.2 ms / min TPS 19.4 / lag 8%", plain(line));
        assertEquals(TuffStyle.mspt(4.2d), find(line, "MSPT 4.2").color());
        assertEquals(TuffStyle.tps(19.4d), find(line, "TPS 19.4").color());
        assertEquals(TuffStyle.utilisation(0.08d), find(line, "lag 8").color());
    }

    @Test
    void aCpuKeyPaintsTheWholeValueAsAUtilisation() {
        final Component line = TuffStyle.line("  cpu: 34.1% of the process");

        assertEquals(TuffStyle.utilisation(0.341d), find(line, "34.1% of the process").color());
        assertEquals("  cpu: 34.1% of the process", plain(line));
    }

    @Test
    void aReportIsPaintedLineForLineAndKeepsItsTextByteForByte() {
        final List<String> lines = ChunkGenReport.overview(ChunkGenStats.empty());
        final Component block = TuffStyle.report(lines);

        assertEquals(String.join("\n", lines), plain(block));
        final Component title = block.children().get(0);
        assertEquals(TuffStyle.HEADER, title.color());
        assertEquals(lines.get(0), plain(title));
        assertTrue(plain(block).contains(lines.get(2)), "the explanation line survives unchanged");
    }

    @Test
    void theSeparatorAndTheBulletArePartOfTheSameStyle() {
        assertEquals(" | ", plain(TuffStyle.separator()));
        assertEquals(TuffStyle.PRIMARY, TuffStyle.separator().color());
        assertEquals(" - ", plain(TuffStyle.bullet()));
        assertEquals(TuffStyle.LIST, TuffStyle.bullet().color());
        assertTrue(TuffStyle.bullet().hasDecoration(TextDecoration.BOLD));
    }

    private static String plain(final Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }

    private static Component find(final Component root, final String needle) {
        if (root instanceof TextComponent text && text.content().contains(needle)) {
            return root;
        }
        for (final Component child : root.children()) {
            if (contains(child, needle)) {
                return find(child, needle);
            }
        }
        throw new AssertionError("no component contains '" + needle + "'");
    }

    private static boolean contains(final Component root, final String needle) {
        if (root instanceof TextComponent text && text.content().contains(needle)) {
            return true;
        }
        for (final Component child : root.children()) {
            if (contains(child, needle)) {
                return true;
            }
        }
        return false;
    }
}
