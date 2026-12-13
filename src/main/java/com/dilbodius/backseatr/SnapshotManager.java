package com.dilbodius.backseatr;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.chat.ChatColorType;
import net.runelite.client.chat.ChatMessageBuilder;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.chat.QueuedMessage;
import net.runelite.client.ui.DrawManager;

/**
 * Orchestrates captures. Every capture is one folder:
 *
 *   <root>/<timestamp>_<reason>/metadata.json
 *   <root>/<timestamp>_<reason>/snapshot_1.json + snapshot_1.png   (snapshot_2..N for bursts)
 *
 * metadata.json holds datetime, reason(s), trigger kind, and blank label/notes for manual labeling.
 */
@Slf4j
@Singleton
public class SnapshotManager
{
	public enum Trigger
	{
		MANUAL, ROLLING, AUTOMATIC
	}

	private static class Reason
	{
		final String type;
		final String detail;

		Reason(String type, String detail)
		{
			this.type = type;
			this.detail = detail;
		}
	}

	private static class Capture
	{
		final Trigger trigger;
		final String id;
		final Path dir;
		final List<Reason> reasons;
		final int count;
		final boolean respond;

		Capture(Trigger trigger, String id, Path dir, List<Reason> reasons, int count, boolean respond)
		{
			this.trigger = trigger;
			this.id = id;
			this.dir = dir;
			this.reasons = reasons;
			this.count = count;
			this.respond = respond;
		}
	}

	private static final int ROLLING_GROUP_SIZE = 3;
	private static final long COALESCE_MS = 1000;

	private static final DateTimeFormatter DIR_TS =
		DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss").withZone(ZoneId.systemDefault());
	private static final DateTimeFormatter CLOCK =
		DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

	@Inject
	private Client client;

	@Inject
	private ClientThread clientThread;

	@Inject
	private DrawManager drawManager;

	@Inject
	private ChatMessageManager chatMessageManager;

	@Inject
	private BackseatrConfig config;

	@Inject
	private GameStateCollector collector;

	@Inject
	private BackseatrOverlay overlay;

	@Inject
	private Gson gson;

	@Inject
	private AiResponder aiResponder;

	private ScheduledExecutorService scheduler;
	private ExecutorService io;
	private Gson jsonWriter;
	private ScheduledFuture<?> rollingFuture;
	private volatile boolean rolling;

	// automatic-trigger bookkeeping (guarded by this)
	private final Map<String, Long> lastAutoByType = new HashMap<>();
	private final List<Reason> pendingAuto = new ArrayList<>();
	private boolean autoFlushScheduled;

	// ------------------------------------------------------------------ lifecycle

	public synchronized void start()
	{
		scheduler = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "backseatr-scheduler"));
		io = Executors.newSingleThreadExecutor(r -> daemon(r, "backseatr-io"));
		jsonWriter = gson.newBuilder().setPrettyPrinting().serializeNulls().create();
	}

	public synchronized void stop()
	{
		rolling = false;
		if (rollingFuture != null)
		{
			rollingFuture.cancel(false);
			rollingFuture = null;
		}
		pendingAuto.clear();
		autoFlushScheduled = false;
		lastAutoByType.clear();
		if (scheduler != null)
		{
			scheduler.shutdownNow();
			scheduler = null;
		}
		if (io != null)
		{
			io.shutdown(); // let in-flight writes finish
			io = null;
		}
	}

	// ------------------------------------------------------------------ manual

	/** Hotkey entry point (AWT thread). Single snapshot. */
	public void snapshotNow()
	{
		ScheduledExecutorService s = scheduler;
		if (s == null)
		{
			return;
		}
		s.execute(() -> startCapture(Trigger.MANUAL,
			Collections.singletonList(new Reason("manual", null)), 1, null));
	}

	// ------------------------------------------------------------------ rolling

	/** Hotkey entry point (AWT thread). */
	public synchronized void toggleRolling()
	{
		if (scheduler == null)
		{
			return;
		}
		if (rolling)
		{
			rolling = false;
			if (rollingFuture != null)
			{
				rollingFuture.cancel(false);
				rollingFuture = null;
			}
			notifyPlayer("Rolling capture OFF.");
		}
		else
		{
			rolling = true;
			notifyPlayer("Rolling capture ON (" + ROLLING_GROUP_SIZE + " snapshots, " + config.rollingIntervalSeconds()
				+ "s apart, then " + config.rollingGapSeconds() + "s gap).");
			rollingFuture = scheduler.schedule(this::rollingGroup, 0, TimeUnit.MILLISECONDS);
		}
	}

	private void rollingGroup()
	{
		if (!rolling)
		{
			return;
		}
		startCapture(Trigger.ROLLING, Collections.singletonList(new Reason("rolling", null)),
			ROLLING_GROUP_SIZE, () ->
			{
				synchronized (this)
				{
					if (rolling)
					{
						rollingFuture = schedule(this::rollingGroup, config.rollingGapSeconds());
					}
				}
			});
	}

	// ------------------------------------------------------------------ automatic

	/**
	 * Called by AutoTriggerManager (client thread). Applies the per-type cooldown, then coalesces
	 * triggers that arrive within COALESCE_MS into a single capture with multiple reasons.
	 */
	public synchronized void requestAuto(String type, String detail)
	{
		if (scheduler == null)
		{
			return;
		}
		long now = System.currentTimeMillis();
		Long last = lastAutoByType.get(type);
		if (last != null && now - last < config.autoCooldownSeconds() * 1000L)
		{
			return;
		}
		lastAutoByType.put(type, now);
		pendingAuto.add(new Reason(type, detail));
		if (!autoFlushScheduled)
		{
			autoFlushScheduled = true;
			try
			{
				scheduler.schedule(this::flushAuto, COALESCE_MS, TimeUnit.MILLISECONDS);
			}
			catch (RejectedExecutionException e)
			{
				autoFlushScheduled = false;
			}
		}
	}

	private void flushAuto()
	{
		List<Reason> reasons;
		synchronized (this)
		{
			reasons = new ArrayList<>(pendingAuto);
			pendingAuto.clear();
			autoFlushScheduled = false;
		}
		if (!reasons.isEmpty())
		{
			startCapture(Trigger.AUTOMATIC, reasons, config.autoSnapshotCount(), null);
		}
	}

	// ------------------------------------------------------------------ capture pipeline

	/** Scheduler thread. Creates the folder + metadata, then runs the burst. */
	private void startCapture(Trigger trigger, List<Reason> reasons, int count, Runnable onComplete)
	{
		if (client.getGameState() != GameState.LOGGED_IN)
		{
			if (trigger == Trigger.MANUAL)
			{
				notifyPlayer("Can't take a snapshot while logged out.");
			}
			if (onComplete != null)
			{
				onComplete.run();
			}
			return;
		}

		try
		{
			Capture c = newCapture(trigger, reasons, count);
			burstStep(c, 0, onComplete);
		}
		catch (RuntimeException e)
		{
			log.warn("Failed to start capture", e);
			if (onComplete != null)
			{
				onComplete.run();
			}
		}
	}

	private Capture newCapture(Trigger trigger, List<Reason> reasons, int count)
	{
		Instant now = Instant.now();
		String base = DIR_TS.format(now) + "_" + slug(reasons.get(0).type);
		Path dir = uniqueDir(rootDir(), base);
		Capture c = new Capture(trigger, dir.getFileName().toString(), dir, reasons, count,
			aiResponder.shouldRespond(trigger));
		writeMetadata(c, now);
		return c;
	}

	private void burstStep(Capture c, int idx, Runnable onComplete)
	{
		if (c.trigger == Trigger.ROLLING && !rolling)
		{
			return;
		}

		try
		{
			takeSnapshot(c, idx);
		}
		catch (RuntimeException e)
		{
			log.warn("Snapshot failed", e);
		}

		if (idx + 1 < c.count)
		{
			schedule(() -> burstStep(c, idx + 1, onComplete), config.rollingIntervalSeconds());
		}
		else if (onComplete != null)
		{
			onComplete.run();
		}
	}

	private void takeSnapshot(Capture c, int idx)
	{
		clientThread.invoke(() ->
		{
			if (client.getGameState() != GameState.LOGGED_IN || client.getLocalPlayer() == null)
			{
				return;
			}

			final Instant now = Instant.now();
			final JsonObject state;
			try
			{
				state = collector.collect(c.id, idx + 1, now);
			}
			catch (Exception e)
			{
				log.warn("Failed to collect game state", e);
				notifyPlayer("Snapshot failed while reading game state (see client log).");
				return;
			}

			// Ask the model about the first snapshot of each capture only (not every burst frame)
			if (idx == 0 && c.respond)
			{
				aiResponder.requestResponse(describeReasons(c.reasons), state, c.dir);
			}

			// Hide the Backseatr overlay so the bubble doesn't end up in the training screenshot
			overlay.setHiddenForCapture(true);
			drawManager.requestNextFrameListener(image ->
			{
				overlay.setHiddenForCapture(false);
				submitIo(() -> write(c, idx, image, state, now));
			});
		});
	}

	private void write(Capture c, int idx, Image image, JsonObject state, Instant now)
	{
		try
		{
			Files.createDirectories(c.dir);
			String name = "snapshot_" + (idx + 1);
			ImageIO.write(toBuffered(image), "png", c.dir.resolve(name + ".png").toFile());
			Files.write(c.dir.resolve(name + ".json"), jsonWriter.toJson(state).getBytes(StandardCharsets.UTF_8));

			String prefix = c.count == 1
				? "Snapshot saved"
				: c.reasons.get(0).type + " " + (idx + 1) + "/" + c.count + " saved";
			notifyPlayer(prefix + " at " + CLOCK.format(now) + " -> " + c.dir);
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("Failed to save snapshot to {}", c.dir, e);
			notifyPlayer("Snapshot FAILED to save: " + e.getMessage());
		}
	}

	private void writeMetadata(Capture c, Instant now)
	{
		JsonObject o = new JsonObject();
		o.addProperty("schemaVersion", GameStateCollector.SCHEMA_VERSION);
		o.addProperty("captureId", c.id);
		o.addProperty("datetime", ZonedDateTime.ofInstant(now, ZoneId.systemDefault())
			.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
		o.addProperty("epochMs", now.toEpochMilli());
		o.addProperty("trigger", c.trigger.name().toLowerCase());
		o.addProperty("reason", c.reasons.get(0).type);

		JsonArray details = new JsonArray();
		for (Reason r : c.reasons)
		{
			JsonObject d = new JsonObject();
			d.addProperty("type", r.type);
			d.addProperty("detail", r.detail);
			details.add(d);
		}
		o.add("details", details);

		o.addProperty("snapshotCount", c.count);
		o.addProperty("responseRequested", c.respond);
		o.addProperty("intervalSeconds", c.count > 1 ? config.rollingIntervalSeconds() : 0);
		o.add("label", JsonNull.INSTANCE); // fill in manually
		o.add("notes", JsonNull.INSTANCE);

		submitIo(() ->
		{
			try
			{
				Files.createDirectories(c.dir);
				Files.write(c.dir.resolve("metadata.json"), jsonWriter.toJson(o).getBytes(StandardCharsets.UTF_8));
			}
			catch (IOException e)
			{
				log.warn("Failed to write metadata", e);
			}
		});
	}

	// ------------------------------------------------------------------ helpers

	/** Plain-English reason text for the model prompt. */
	private static String describeReasons(List<Reason> reasons)
	{
		List<String> parts = new ArrayList<>();
		for (Reason r : reasons)
		{
			if (r.type.equals("manual"))
			{
				parts.add("the player manually requested a comment");
			}
			else if (r.type.equals("rolling"))
			{
				parts.add("routine periodic check-in, nothing specific triggered it");
			}
			else
			{
				parts.add(r.type + (r.detail != null ? ": " + r.detail : ""));
			}
		}
		return String.join("; ", parts);
	}

	private synchronized ScheduledFuture<?> schedule(Runnable r, long seconds)
	{
		if (scheduler == null)
		{
			return null;
		}
		try
		{
			return scheduler.schedule(r, seconds, TimeUnit.SECONDS);
		}
		catch (RejectedExecutionException e)
		{
			return null;
		}
	}

	private void submitIo(Runnable r)
	{
		ExecutorService e = io;
		if (e != null)
		{
			e.execute(r);
		}
	}

	private void notifyPlayer(String msg)
	{
		if (!config.chatConfirmation())
		{
			return;
		}
		String formatted = new ChatMessageBuilder()
			.append(ChatColorType.NORMAL).append("Backseatr: ")
			.append(ChatColorType.HIGHLIGHT).append(msg)
			.build();
		clientThread.invoke(() -> chatMessageManager.queue(QueuedMessage.builder()
			.type(ChatMessageType.CONSOLE)
			.runeLiteFormattedMessage(formatted)
			.build()));
	}

	private Path rootDir()
	{
		String p = config.outputDirectory().trim();
		if (p.equals("~") || p.startsWith("~/") || p.startsWith("~\\"))
		{
			p = System.getProperty("user.home") + p.substring(1);
		}
		return Paths.get(p);
	}

	private static Path uniqueDir(Path parent, String base)
	{
		Path p = parent.resolve(base);
		int n = 2;
		while (Files.exists(p))
		{
			p = parent.resolve(base + "_" + n++);
		}
		return p;
	}

	private static String slug(String s)
	{
		return s.toLowerCase().replaceAll("[^a-z0-9_]+", "-");
	}

	private static BufferedImage toBuffered(Image image)
	{
		if (image instanceof BufferedImage)
		{
			return (BufferedImage) image;
		}
		BufferedImage bi = new BufferedImage(image.getWidth(null), image.getHeight(null), BufferedImage.TYPE_INT_RGB);
		Graphics2D g = bi.createGraphics();
		g.drawImage(image, 0, 0, null);
		g.dispose();
		return bi;
	}

	private static Thread daemon(Runnable r, String name)
	{
		Thread t = new Thread(r, name);
		t.setDaemon(true);
		return t;
	}
}