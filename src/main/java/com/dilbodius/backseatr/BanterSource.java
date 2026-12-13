package com.dilbodius.backseatr;

import java.util.function.Consumer;

/**
 * Anything that can produce banter lines. FileBanterSource is the stand-in;
 * an LlmBanterSource can implement this later with no UI changes.
 */
public interface BanterSource
{
	/** Begin producing messages; each one is passed to {@code sink} (called from a background thread). */
	void start(Consumer<String> sink);

	void stop();
}
