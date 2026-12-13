package com.dilbodius.backseatr;

import com.google.inject.Provides;
import javax.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.input.KeyManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.util.HotkeyListener;

@Slf4j
@PluginDescriptor(
	name = "Backseatr",
	description = "Banter overlay plus snapshot collection for building a finetuning dataset",
	tags = {"banter", "ai", "dataset", "screenshot", "llm"}
)
public class BackseatrPlugin extends Plugin
{
	@Inject
	private BackseatrConfig config;

	@Inject
	private OverlayManager overlayManager;

	@Inject
	private BackseatrOverlay overlay;

	@Inject
	private KeyManager keyManager;

	@Inject
	private EventBus eventBus;

	@Inject
	private RecentEventTracker eventTracker;

	@Inject
	private AutoTriggerManager autoTriggerManager;

	@Inject
	private SnapshotManager snapshotManager;

	@Inject
	private AiResponder aiResponder;

	private BanterSource banterSource;

	// Suppliers are read lazily, so rebinding keys in the config panel takes effect immediately
	private final HotkeyListener snapshotListener = new HotkeyListener(() -> config.snapshotHotkey())
	{
		@Override
		public void hotkeyPressed()
		{
			snapshotManager.snapshotNow();
		}
	};

	private final HotkeyListener rollingListener = new HotkeyListener(() -> config.rollingHotkey())
	{
		@Override
		public void hotkeyPressed()
		{
			snapshotManager.toggleRolling();
		}
	};

	@Provides
	BackseatrConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(BackseatrConfig.class);
	}

	@Override
	protected void startUp()
	{
		overlayManager.add(overlay);
		eventBus.register(eventTracker);
		eventBus.register(autoTriggerManager);
		snapshotManager.start();
		aiResponder.start();
		keyManager.registerKeyListener(snapshotListener);
		keyManager.registerKeyListener(rollingListener);

		// Swap this for an LlmBanterSource later; nothing else needs to change.
		banterSource = new FileBanterSource(() -> config.banterFile());
		banterSource.start(overlay::enqueue);
	}

	@Override
	protected void shutDown()
	{
		if (banterSource != null)
		{
			banterSource.stop();
			banterSource = null;
		}
		keyManager.unregisterKeyListener(snapshotListener);
		keyManager.unregisterKeyListener(rollingListener);
		snapshotManager.stop();
		aiResponder.stop();
		eventBus.unregister(autoTriggerManager);
		eventBus.unregister(eventTracker);
		overlayManager.remove(overlay);
		overlay.clear();
	}
}