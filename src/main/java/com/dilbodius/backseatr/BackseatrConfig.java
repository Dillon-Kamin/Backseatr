package com.dilbodius.backseatr;

import java.awt.Color;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.io.File;
import net.runelite.client.RuneLite;
import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigSection;
import net.runelite.client.config.Keybind;
import net.runelite.client.config.Range;
import net.runelite.client.config.Units;

@ConfigGroup(BackseatrConfig.GROUP)
public interface BackseatrConfig extends Config
{
	String GROUP = "backseatr";

	// ------------------------------------------------------------------ sections

	@ConfigSection(name = "Banter source", description = "Where banter text comes from (stand-in for the LLM)", position = 0)
	String sourceSection = "sourceSection";

	@ConfigSection(name = "Banter display", description = "How the avatar and speech bubble look", position = 1)
	String displaySection = "displaySection";

	@ConfigSection(name = "Data collection", description = "Hotkeys, timing and output for snapshots", position = 2)
	String collectionSection = "collectionSection";

	@ConfigSection(name = "Automatic snapshots", description = "Take snapshots automatically when something notable happens", position = 3)
	String autoSection = "autoSection";

	@ConfigSection(name = "AI responses", description = "Request banter from a local Ollama model when snapshots are taken", position = 4)
	String aiSection = "aiSection";

	@ConfigSection(name = "Snapshot contents", description = "How much game state goes into each snapshot", position = 4)
	String contentsSection = "contentsSection";

	@ConfigSection(name = "Chat capture", description = "Which chat channels are recorded in snapshots", position = 5)
	String chatSection = "chatSection";

	// ------------------------------------------------------------------ banter source

	@ConfigItem(
		keyName = "banterFile",
		name = "Banter file",
		description = "Each new line appended to this file becomes one banter message. End lines with a newline.",
		section = sourceSection,
		position = 0
	)
	default String banterFile()
	{
		return new File(RuneLite.RUNELITE_DIR, "backseatr/banter.txt").getAbsolutePath();
	}

	// ------------------------------------------------------------------ display

	@Range(min = 8, max = 40)
	@ConfigItem(keyName = "fontSize", name = "Font size", description = "Speech bubble font size", section = displaySection, position = 0)
	default int fontSize()
	{
		return 13;
	}

	@Range(min = 2, max = 60)
	@Units(Units.SECONDS)
	@ConfigItem(keyName = "bubbleDuration", name = "Bubble duration", description = "How long each message stays up", section = displaySection, position = 1)
	default int bubbleDuration()
	{
		return 8;
	}

	@Range(min = 120, max = 600)
	@Units(Units.PIXELS)
	@ConfigItem(keyName = "bubbleWidth", name = "Bubble width", description = "Maximum width of the speech bubble", section = displaySection, position = 2)
	default int bubbleWidth()
	{
		return 320;
	}

	@Range(min = 10, max = 100)
	@Units(Units.PERCENT)
	@ConfigItem(keyName = "bubbleOpacity", name = "Bubble opacity", description = "Opacity of the bubble background", section = displaySection, position = 3)
	default int bubbleOpacity()
	{
		return 90;
	}

	@Range(min = 24, max = 128)
	@Units(Units.PIXELS)
	@ConfigItem(keyName = "avatarSize", name = "Avatar size", description = "Diameter of the avatar circle", section = displaySection, position = 4)
	default int avatarSize()
	{
		return 100;
	}

	@ConfigItem(keyName = "avatarColor", name = "Avatar color", description = "Color of the avatar circle", section = displaySection, position = 5)
	default Color avatarColor()
	{
		return new Color(255, 152, 31);
	}

	@ConfigItem(
		keyName = "showAvatarWhenIdle",
		name = "Show avatar when idle",
		description = "Keep the avatar visible between messages (also makes it easy to drag into position)",
		section = displaySection,
		position = 6
	)
	default boolean showAvatarWhenIdle()
	{
		return true;
	}

	// ------------------------------------------------------------------ data collection

	@ConfigItem(keyName = "snapshotHotkey", name = "Snapshot hotkey", description = "Takes a single snapshot", section = collectionSection, position = 0)
	default Keybind snapshotHotkey()
	{
		return new Keybind(KeyEvent.VK_S, InputEvent.CTRL_DOWN_MASK | InputEvent.SHIFT_DOWN_MASK);
	}

	@ConfigItem(keyName = "rollingHotkey", name = "Rolling hotkey", description = "Toggles rolling capture (groups of 3 snapshots)", section = collectionSection, position = 1)
	default Keybind rollingHotkey()
	{
		return new Keybind(KeyEvent.VK_R, InputEvent.CTRL_DOWN_MASK | InputEvent.SHIFT_DOWN_MASK);
	}

	@Range(min = 1, max = 600)
	@Units(Units.SECONDS)
	@ConfigItem(
		keyName = "rollingIntervalSeconds",
		name = "Snapshot interval (x)",
		description = "Seconds between snapshots inside a group (applies to rolling groups and automatic bursts)",
		section = collectionSection,
		position = 2
	)
	default int rollingIntervalSeconds()
	{
		return 5;
	}

	@Range(min = 1, max = 3600)
	@Units(Units.SECONDS)
	@ConfigItem(keyName = "rollingGapSeconds", name = "Group gap (y)", description = "Seconds between the last snapshot of a rolling group and the first of the next", section = collectionSection, position = 3)
	default int rollingGapSeconds()
	{
		return 30;
	}

	@ConfigItem(keyName = "outputDirectory", name = "Output directory", description = "Where snapshots are saved. A leading ~ is expanded to your home directory.", section = collectionSection, position = 4)
	default String outputDirectory()
	{
		return new File(RuneLite.RUNELITE_DIR, "backseatr/snapshots").getAbsolutePath();
	}

	@ConfigItem(keyName = "chatConfirmation", name = "Chat confirmation", description = "Post a game message whenever a snapshot is saved", section = collectionSection, position = 5)
	default boolean chatConfirmation()
	{
		return true;
	}

	// ------------------------------------------------------------------ automatic snapshots

	@ConfigItem(keyName = "autoEnabled", name = "Enable automatic snapshots", description = "Master switch for all automatic triggers below", section = autoSection, position = 0)
	default boolean autoEnabled()
	{
		return true;
	}

	@Range(min = 1, max = 5)
	@ConfigItem(keyName = "autoSnapshotCount", name = "Snapshots per trigger", description = "How many snapshots each automatic trigger takes (spaced by the snapshot interval)", section = autoSection, position = 1)
	default int autoSnapshotCount()
	{
		return 3;
	}

	@Range(min = 0, max = 600)
	@Units(Units.SECONDS)
	@ConfigItem(keyName = "autoCooldownSeconds", name = "Cooldown per trigger type", description = "Minimum time between automatic snapshots of the same trigger type", section = autoSection, position = 2)
	default int autoCooldownSeconds()
	{
		return 30;
	}

	@ConfigItem(keyName = "autoLoot", name = "Expensive loot", description = "Snapshot when a single drop is worth at least the threshold below", section = autoSection, position = 3)
	default boolean autoLoot()
	{
		return true;
	}

	@Range(min = 1, max = Integer.MAX_VALUE)
	@ConfigItem(keyName = "lootValueThreshold", name = "Loot value threshold (gp)", description = "Total GE value of one drop needed to trigger", section = autoSection, position = 4)
	default int lootValueThreshold()
	{
		return 100000;
	}

	@ConfigItem(keyName = "autoBossKill", name = "Boss kill", description = "Snapshot on a kill-count message (bosses, raids, etc.)", section = autoSection, position = 5)
	default boolean autoBossKill()
	{
		return true;
	}

	@ConfigItem(keyName = "autoDeath", name = "Player death", description = "Snapshot when you die", section = autoSection, position = 6)
	default boolean autoDeath()
	{
		return true;
	}

	@ConfigItem(keyName = "autoPet", name = "Pet drop", description = "Snapshot when you receive a pet", section = autoSection, position = 7)
	default boolean autoPet()
	{
		return true;
	}

	@ConfigItem(keyName = "autoCollectionLog", name = "New collection log item", description = "Requires the in-game collection log notification setting to be on", section = autoSection, position = 8)
	default boolean autoCollectionLog()
	{
		return true;
	}

	@ConfigItem(keyName = "autoLevelUp", name = "Level up", description = "Snapshot when a skill's real level increases", section = autoSection, position = 9)
	default boolean autoLevelUp()
	{
		return true;
	}

	@ConfigItem(keyName = "autoQuest", name = "Quest complete", description = "Snapshot when you complete a quest", section = autoSection, position = 10)
	default boolean autoQuest()
	{
		return true;
	}

	@ConfigItem(keyName = "autoLowHp", name = "Low HP", description = "Snapshot when your HP drops below the threshold (can be noisy)", section = autoSection, position = 11)
	default boolean autoLowHp()
	{
		return false;
	}

	@Range(min = 1, max = 50)
	@Units(Units.PERCENT)
	@ConfigItem(keyName = "lowHpThresholdPercent", name = "Low HP threshold", description = "HP percentage that counts as low", section = autoSection, position = 12)
	default int lowHpThresholdPercent()
	{
		return 25;
	}

	// ------------------------------------------------------------------ snapshot contents

	@Range(min = 1, max = 20)
	@ConfigItem(keyName = "nearbyRadius", name = "Nearby radius (tiles)", description = "Radius for nearby NPCs, players, objects and ground items", section = contentsSection, position = 0)
	default int nearbyRadius()
	{
		return 8;
	}

	@Range(min = 5, max = 100)
	@ConfigItem(keyName = "maxNearbyEntities", name = "Max entries per list", description = "Caps each nearby list (closest first)", section = contentsSection, position = 1)
	default int maxNearbyEntities()
	{
		return 30;
	}

	@Range(min = 10, max = 600)
	@Units(Units.SECONDS)
	@ConfigItem(keyName = "recentEventWindowSeconds", name = "Recent event window", description = "How far back recent events (XP, loot, chat, animations, hits) are included", section = contentsSection, position = 2)
	default int recentEventWindowSeconds()
	{
		return 60;
	}

	// ------------------------------------------------------------------ AI responses

	@ConfigItem(keyName = "aiEnabled", name = "Enable AI responses", description = "Request a banter reply from the local model whenever a snapshot is taken (see the trigger checkboxes below)", section = aiSection, position = 0)
	default boolean aiEnabled()
	{
		return false;
	}

	@ConfigItem(keyName = "aiEndpoint", name = "Ollama URL", description = "Base URL of the Ollama server", section = aiSection, position = 1)
	default String aiEndpoint()
	{
		return "http://localhost:11434";
	}

	@ConfigItem(keyName = "aiModel", name = "Model", description = "Exact model name as shown by 'ollama list'", section = aiSection, position = 2)
	default String aiModel()
	{
		return "hf.co/unsloth/Qwen3-4B-Instruct-2507-GGUF:Q4_K_M";
	}

	@ConfigItem(keyName = "aiSystemPromptFile", name = "System prompt file", description = "Text file holding the system prompt. Created with a default on first use and re-read on every request, so you can edit it live.", section = aiSection, position = 3)
	default String aiSystemPromptFile()
	{
		return new File(RuneLite.RUNELITE_DIR, "backseatr/system_prompt.txt").getAbsolutePath();
	}

	@ConfigItem(keyName = "aiContextMode", name = "Context mode", description = "How much of the snapshot state the model sees (snapshots on disk are always full)", section = aiSection, position = 4)
	default ContextMode aiContextMode()
	{
		return ContextMode.FULL;
	}

	@Range(min = 0, max = 20)
	@ConfigItem(keyName = "aiMemoryCount", name = "Memory (past replies)", description = "How many of the model's previous replies it is shown (0 disables)", section = aiSection, position = 5)
	default int aiMemoryCount()
	{
		return 5;
	}

	@Range(min = 0, max = 200)
	@Units(Units.PERCENT)
	@ConfigItem(keyName = "aiTemperature", name = "Temperature", description = "Sampling temperature as a percentage (80% = 0.8)", section = aiSection, position = 6)
	default int aiTemperature()
	{
		return 80;
	}

	@Range(min = 30, max = 1000)
	@ConfigItem(keyName = "aiMaxTokens", name = "Max response tokens", description = "Upper limit on the length of the model's reply", section = aiSection, position = 7)
	default int aiMaxTokens()
	{
		return 150;
	}

	@Range(min = 2048, max = 131072)
	@ConfigItem(keyName = "aiNumCtx", name = "Context window (tokens)", description = "Sent to Ollama as num_ctx. Must be large enough for the whole prompt or Ollama silently truncates it.", section = aiSection, position = 8)
	default int aiNumCtx()
	{
		return 8192;
	}

	@Range(min = 5, max = 300)
	@Units(Units.SECONDS)
	@ConfigItem(keyName = "aiTimeoutSeconds", name = "Request timeout", description = "Give up on a request after this long (the first one can be slow while the model loads)", section = aiSection, position = 9)
	default int aiTimeoutSeconds()
	{
		return 60;
	}

	@ConfigItem(keyName = "aiRespondManual", name = "Respond to manual snapshots", description = "Request a reply when you press the snapshot hotkey", section = aiSection, position = 10)
	default boolean aiRespondManual()
	{
		return true;
	}

	@ConfigItem(keyName = "aiRespondRolling", name = "Respond to rolling snapshots", description = "Request a reply at the start of each rolling group", section = aiSection, position = 11)
	default boolean aiRespondRolling()
	{
		return false;
	}

	@ConfigItem(keyName = "aiRespondAutomatic", name = "Respond to automatic snapshots", description = "Request a reply for loot, boss kills, deaths and the other automatic triggers", section = aiSection, position = 12)
	default boolean aiRespondAutomatic()
	{
		return true;
	}

	@ConfigItem(keyName = "aiTwoPassRag", name = "Two-pass RAG query", description = "Extract up to four wiki page names, then retrieve two chunks for each before generating banter", section = aiSection, position = 13)
	default boolean aiTwoPassRag()
	{
		return true;
	}

	// ------------------------------------------------------------------ chat capture

	@ConfigItem(keyName = "chatGame", name = "Game messages", description = "Record game messages", section = chatSection, position = 0)
	default boolean chatGame()
	{
		return true;
	}

	@ConfigItem(keyName = "chatPublic", name = "Public chat", description = "Record public chat", section = chatSection, position = 1)
	default boolean chatPublic()
	{
		return true;
	}

	@ConfigItem(keyName = "chatPrivate", name = "Private chat", description = "Record private messages", section = chatSection, position = 2)
	default boolean chatPrivate()
	{
		return true;
	}

	@ConfigItem(keyName = "chatFriends", name = "Friends chat", description = "Record friends chat", section = chatSection, position = 3)
	default boolean chatFriends()
	{
		return true;
	}

	@ConfigItem(keyName = "chatClan", name = "Clan chat", description = "Record clan chat", section = chatSection, position = 4)
	default boolean chatClan()
	{
		return false;
	}

	@Range(min = 0, max = 50)
	@ConfigItem(keyName = "maxChatMessages", name = "Max chat messages", description = "Most recent chat messages kept per snapshot (0 disables chat capture)", section = chatSection, position = 5)
	default int maxChatMessages()
	{
		return 20;
	}

	@ConfigItem(
		keyName = "defaultEmotion",
		name = "Emotion",
		description = "Fallback avatar expression (used until [Emotion] tags are sent)",
		section = displaySection,
		position = 7
	)
	default Emotion defaultEmotion()
	{
		return Emotion.NEUTRAL;
	}

	@Range(min = -20, max = 50)
	@Units(Units.PIXELS)
	@ConfigItem(
		keyName = "emotionLabelYOffset",
		name = "Emotion label Y offset",
		description = "Vertical offset of the emotion label from the bottom of the avatar",
		section = displaySection,
		position = 8
	)
	default int emotionLabelYOffset()
	{
		return 2;
	}

	@Range(min = 8, max = 24)
	@Units(Units.PIXELS)
	@ConfigItem(
		keyName = "emotionLabelFontSize",
		name = "Emotion label font size",
		description = "Font size of the emotion label",
		section = displaySection,
		position = 9
	)
	default int emotionLabelFontSize()
	{
		return 12;
	}

	@ConfigItem(
		keyName = "emotionLabelColor",
		name = "Emotion label color",
		description = "Color of the emotion label",
		section = displaySection,
		position = 10
	)
	default Color emotionLabelColor()
	{
		return new Color(30, 25, 15);
	}
}