package com.dilbodius.backseatr;

import java.awt.AlphaComposite;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Composite;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.font.FontRenderContext;
import java.awt.geom.Ellipse2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.ToIntFunction;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;
import net.runelite.client.ui.overlay.OverlayPriority;
import net.runelite.client.util.ImageUtil;

@Singleton
public class BackseatrOverlay extends Overlay
{
	private static final int PAD = 8;
	private static final int TAIL = 10;
	private static final int ARC = 14;
	private static final int MAX_QUEUE = 25;
	private static final long FADE_IN_MS = 250;
	private static final long FADE_OUT_MS = 400;
	private static final Color AVATAR_OUTLINE = new Color(60, 40, 10);
	private static final Color BUBBLE_BG = new Color(250, 245, 230);
	private static final Color BUBBLE_TEXT = new Color(30, 25, 15);

	private static class Message
	{
		final String text;
		final Emotion emotion;
		final long startMs;
		final long endMs;
		List<String> lines;
		int cachedFontSize = -1;
		int cachedWidth = -1;

		Message(String text, Emotion emotion, long startMs, long durationMs)
		{
			this.text = text;
			this.emotion = emotion;
			this.startMs = startMs;
			this.endMs = startMs + durationMs;
		}
	}

	private final BackseatrConfig config;
	private final Queue<String> queue = new ConcurrentLinkedQueue<>();
	private final Map<Emotion, BufferedImage> sprites = new EnumMap<>(Emotion.class);
	private volatile long captureHiddenUntil;
	private Message current; // render thread only

	@Inject
	private BackseatrOverlay(BackseatrConfig config)
	{
		this.config = config;
		setPosition(OverlayPosition.TOP_LEFT);
		setLayer(OverlayLayer.ABOVE_WIDGETS);
		setPriority(OverlayPriority.MED);
		setMovable(true);
	}

	/** Thread-safe. Called by the banter source. Supports optional leading "[Emotion]" tag. */
	public void enqueue(String text)
	{
		if (text != null && queue.size() < MAX_QUEUE)
		{
			queue.add(text);
		}
	}

	public void clear()
	{
		queue.clear();
		current = null;
	}

	/**
	 * Hides this overlay so it won't appear in a screenshot. Has a 2s safety deadline in case the
	 * frame callback never fires.
	 */
	public void setHiddenForCapture(boolean hidden)
	{
		captureHiddenUntil = hidden ? System.currentTimeMillis() + 2000 : 0;
	}

	private BufferedImage getSprite(Emotion emotion)
	{
		return sprites.computeIfAbsent(emotion, e ->
		{
			try
			{
				return ImageUtil.loadImageResource(BackseatrPlugin.class, e.getResourceName());
			}
			catch (Exception ex)
			{
				return null;
			}
		});
	}

	private void drawAvatar(Graphics2D g, int size, Emotion emotion)
	{
		BufferedImage sprite = getSprite(emotion);
		Shape circle = new Ellipse2D.Float(0, 0, size, size);

		if (sprite != null)
		{
			Shape oldClip = g.getClip();
			g.setClip(circle);
			g.drawImage(sprite, 0, 0, size, size, null);
			g.setClip(oldClip);
		}
		else
		{
			g.setColor(config.avatarColor());
			g.fill(circle);
		}

		g.setColor(AVATAR_OUTLINE);
		g.setStroke(new BasicStroke(2f));
		g.draw(new Ellipse2D.Float(1f, 1f, size - 2f, size - 2f));
	}

	private int drawEmotionLabel(Graphics2D g, int avatar, Emotion emotion)
	{
		int yOffset = config.emotionLabelYOffset();
		Font font = FontManager.getRunescapeFont().deriveFont(Font.ITALIC, (float) config.emotionLabelFontSize());
		g.setFont(font);
		FontMetrics fm = g.getFontMetrics();
		String label = emotion.name().toLowerCase(Locale.ROOT);
		int labelWidth = fm.stringWidth(label);
		g.setColor(config.emotionLabelColor());
		g.drawString(label, (avatar - labelWidth) / 2, avatar + yOffset + fm.getAscent());
		return Math.max(0, yOffset + fm.getHeight());
	}

	@Override
	public Dimension render(Graphics2D g)
	{
		long now = System.currentTimeMillis();
		if (now < captureHiddenUntil)
		{
			return null;
		}

		if (current != null && now >= current.endMs)
		{
			current = null;
		}
		if (current == null)
		{
			String next = queue.poll();
			if (next != null)
			{
				Emotion.ParsedMessage parsed = Emotion.parse(next, config.defaultEmotion());
				current = new Message(parsed.text(), parsed.emotion(), now, config.bubbleDuration() * 1000L);
			}
		}
		if (current == null && !config.showAvatarWhenIdle())
		{
			return null;
		}

		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
		g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
		g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);

		int avatar = config.avatarSize();
		Emotion activeEmotion = current != null ? current.emotion : config.defaultEmotion();
		drawAvatar(g, avatar, activeEmotion);

		if (current == null)
		{
			int labelHeight = drawEmotionLabel(g, avatar, activeEmotion);
			return new Dimension(avatar, avatar + labelHeight);
		}

		// Bubble
		int fontSize = config.fontSize();
		Font font = FontManager.getRunescapeFont().deriveFont((float) fontSize);
		g.setFont(font);
		FontMetrics fm = g.getFontMetrics();

		int bubbleW = config.bubbleWidth();
		int maxTextWidth = Math.max(20, bubbleW - 2 * PAD);
		if (current.lines == null || current.cachedFontSize != fontSize || current.cachedWidth != bubbleW)
		{
			current.lines = wrap(current.text, fm, maxTextWidth);
			current.cachedFontSize = fontSize;
			current.cachedWidth = bubbleW;
		}

		int lineH = fm.getHeight();
		int bubbleH = current.lines.size() * lineH + 2 * PAD;
		int bx = avatar + TAIL;

		float fade = Math.min(1f, Math.min(
			(now - current.startMs) / (float) FADE_IN_MS,
			(current.endMs - now) / (float) FADE_OUT_MS));
		fade = Math.max(0f, fade);

		Composite old = g.getComposite();

		g.setComposite(AlphaComposite.SrcOver.derive(fade * config.bubbleOpacity() / 100f));
		int tailY = Math.max(ARC, Math.min(avatar / 2, bubbleH - ARC));
		Polygon tail = new Polygon(
			new int[]{bx + 1, bx - TAIL, bx + 1},
			new int[]{tailY - 6, tailY, tailY + 6},
			3);
		g.setColor(BUBBLE_BG);
		g.fill(new RoundRectangle2D.Float(bx, 0, bubbleW, bubbleH, ARC, ARC));
		g.fill(tail);

		g.setComposite(AlphaComposite.SrcOver.derive(fade));
		g.setColor(BUBBLE_TEXT);
		int y = PAD + fm.getAscent();
		for (String line : current.lines)
		{
			g.drawString(line, bx + PAD, y);
			y += lineH;
		}

		g.setComposite(old);
		int labelHeight = drawEmotionLabel(g, avatar, activeEmotion);
		return new Dimension(bx + bubbleW, Math.max(avatar + labelHeight, bubbleH));
	}

	private static List<String> wrap(String text, FontMetrics fm, int maxWidth)
	{
		List<String> lines = new ArrayList<>();
		if (text == null || text.isEmpty())
		{
			lines.add("");
			return lines;
		}

		// Respect explicit newlines first, then wrap each paragraph
		String[] paragraphs = text.split("\\R", -1);
		for (String paragraph : paragraphs)
		{
			String trimmed = paragraph.trim();
			if (trimmed.isEmpty())
			{
				lines.add("");
				continue;
			}

			StringBuilder line = new StringBuilder();
			for (String word : trimmed.split("\\s+"))
			{
				if (word.isEmpty())
				{
					continue;
				}

				// Hard-break a single word wider than maxWidth
				while (word.length() > 1 && fm.stringWidth(word) > maxWidth)
				{
					int cut = word.length() - 1;
					while (cut > 1 && fm.stringWidth(word.substring(0, cut)) > maxWidth)
					{
						cut--;
					}
					if (line.length() > 0)
					{
						lines.add(line.toString());
						line.setLength(0);
					}
					lines.add(word.substring(0, cut));
					word = word.substring(cut);
				}

				String candidate = line.length() == 0 ? word : line + " " + word;
				if (fm.stringWidth(candidate) <= maxWidth)
				{
					line.setLength(0);
					line.append(candidate);
				}
				else
				{
					if (line.length() > 0)
					{
						lines.add(line.toString());
					}
					line.setLength(0);
					line.append(word);
				}
			}

			if (line.length() > 0)
			{
				lines.add(line.toString());
			}
		}

		if (lines.isEmpty())
		{
			lines.add("");
		}
		return lines;
	}
}