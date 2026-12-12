package io.github.iskortsevsv.video.service;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.RenderingHints;
import java.awt.font.LineBreakMeasurer;
import java.awt.font.TextAttribute;
import java.awt.font.TextLayout;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.text.AttributedString;
import java.util.ArrayList;
import java.util.List;

/** Материалы Creative. В FFmpeg передаются пути к файлам, а текст рисуется отдельно без интерполяции. */
public record CreativeOverlay(Path title, Path voice, boolean mix, boolean preview) {
    /** Рисует короткий титр с переносами в закрытом каталоге задания. */
    public static Path title(TemporaryWorkspace workspace, String text) throws IOException {
        if (text.isEmpty()) {
            return null;
        }
        var image = new BufferedImage(960, 740, BufferedImage.TYPE_INT_ARGB);
        var g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            var font = new Font(Font.SANS_SERIF, Font.BOLD, 66);
            if (font.canDisplayUpTo(text) >= 0) {
                throw new IllegalArgumentException("Для титра используйте буквы и цифры без неподдерживаемых символов.");
            }
            var styled = new AttributedString(text);
            styled.addAttribute(TextAttribute.FONT, font);
            var measurer = new LineBreakMeasurer(styled.getIterator(), g.getFontRenderContext());
            var lines = new ArrayList<TextLayout>();
            while (measurer.getPosition() < text.length()) {
                lines.add(measurer.nextLayout(890));
            }
            int height = lines.size() * 84 + 36;
            if (height > image.getHeight()) {
                throw new IllegalArgumentException("Сократите текст титра.");
            }
            g.setColor(new Color(10, 15, 25, 205));
            g.fillRoundRect(0, 0, image.getWidth(), height, 38, 38);
            g.setColor(Color.WHITE);
            for (int i = 0; i < lines.size(); i++) {
                TextLayout line = lines.get(i);
                line.draw(g, (960 - line.getVisibleAdvance()) / 2, 82 + i * 84);
            }
            var path = workspace.file("creative-title.png");
            ImageIO.write(image.getSubimage(0, 0, 960, height), "png", path.toFile());
            return path;
        } finally {
            g.dispose();
        }
    }

    /** Добавляет титр поверх смонтированной дорожки и подмешивает либо заменяет исходный звук. */
    void append(List<String> args, StringBuilder graph, int index, boolean originalAudio,
            String duration) {
        if (title != null) {
            args.addAll(List.of("-protocol_whitelist", "file", "-threads", "1", "-i", title.toString()));
            graph.append("[").append(index++).append(":v:0][picture]")
                    .append("scale2ref=w='trunc(min(iw*0.88,ih*0.3*mdar)/2)*2':h=ow/mdar[card][base];")
                    .append("[base][card]overlay=x=(W-w)/2:y=H*0.12:enable='lt(t,5)'[outv]");
        } else {
            graph.append("[picture]null[outv]");
        }
        if (voice != null) {
            args.addAll(List.of("-protocol_whitelist", "file", "-threads", "1",
                    "-t", duration, "-i", voice.toString()));
            graph.append(";[").append(index).append(":a:0]asetpts=PTS-STARTPTS,aresample=48000,")
                    .append("apad=whole_dur=").append(duration).append(",atrim=duration=").append(duration);
            if (originalAudio) {
                graph.append("[speech];[sound]volume=0.18[bed];[speech][bed]")
                        .append("amix=inputs=2:duration=first:normalize=0,alimiter=limit=0.96:level=0");
            }
            graph.append("[outa]");
        } else if (originalAudio) {
            graph.append(";[sound]anull[outa]");
        }
    }
}
