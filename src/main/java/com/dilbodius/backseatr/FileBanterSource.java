package com.dilbodius.backseatr;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * Tails a text file: every complete line appended after the plugin starts becomes a message.
 * Pre-existing content is ignored so you don't get a flood of old lines on startup.
 */
@Slf4j
public class FileBanterSource implements BanterSource
{
	private static final long POLL_MS = 500;

	private final Supplier<String> pathSupplier;
	private ScheduledExecutorService executor;
	private Consumer<String> sink;
	private String currentPath;
	private long offset;

	public FileBanterSource(Supplier<String> pathSupplier)
	{
		this.pathSupplier = pathSupplier;
	}

	@Override
	public void start(Consumer<String> sink)
	{
		this.sink = sink;
		executor = Executors.newSingleThreadScheduledExecutor(r ->
		{
			Thread t = new Thread(r, "backseatr-banter-file");
			t.setDaemon(true);
			return t;
		});
		executor.scheduleWithFixedDelay(this::poll, 0, POLL_MS, TimeUnit.MILLISECONDS);
	}

	@Override
	public void stop()
	{
		if (executor != null)
		{
			executor.shutdownNow();
			executor = null;
		}
	}

	private void poll()
	{
		try
		{
			String path = pathSupplier.get();
			File file = new File(path);

			if (!path.equals(currentPath))
			{
				// New (or first) path: ensure it exists and start tailing from the end
				currentPath = path;
				File parent = file.getParentFile();
				if (parent != null)
				{
					parent.mkdirs();
				}
				if (!file.exists())
				{
					file.createNewFile();
				}
				offset = file.length();
				return;
			}

			if (!file.exists())
			{
				offset = 0;
				return;
			}

			long len = file.length();
			if (len < offset)
			{
				offset = 0; // truncated or replaced
			}
			if (len == offset)
			{
				return;
			}

			byte[] buf = new byte[(int) Math.min(len - offset, 1 << 20)];
			try (RandomAccessFile raf = new RandomAccessFile(file, "r"))
			{
				raf.seek(offset);
				raf.readFully(buf);
			}

			int lastNewline = -1;
			for (int i = buf.length - 1; i >= 0; i--)
			{
				if (buf[i] == '\n')
				{
					lastNewline = i;
					break;
				}
			}
			if (lastNewline < 0)
			{
				return; // partial line, wait for the rest
			}

			String chunk = new String(buf, 0, lastNewline + 1, StandardCharsets.UTF_8);
			offset += lastNewline + 1;

			for (String line : chunk.split("\\r?\\n"))
			{
				line = line.trim();
				if (!line.isEmpty())
				{
					sink.accept(line);
				}
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("Banter file poll failed", e);
		}
	}
}
