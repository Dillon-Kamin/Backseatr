package com.dilbodius.backseatr;

import java.util.Collection;
import java.util.EnumMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Skill;
import net.runelite.api.events.ActorDeath;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.StatChanged;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.NpcLootReceived;
import net.runelite.client.events.PlayerLootReceived;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStack;
import net.runelite.client.util.Text;

/**
 * Detects notable moments and asks SnapshotManager to capture them. Registered on the EventBus by
 * the plugin; all handlers run on the client thread.
 */
@Singleton
public class AutoTriggerManager
{
	// "Your Zulrah kill count is: 12."  /  "Your Barrows chest count is: 5."  /  "Your subdued Wintertodt count is: 3."
	private static final Pattern KILL_COUNT =
		Pattern.compile("^Your (?:subdued )?(.+?)(?: (?:kill|chest|completion|success))? count is: ?([\\d,]+)");
	private static final Pattern COLLECTION_LOG = Pattern.compile("New item added to your collection log: (.+)");
	private static final Pattern QUEST = Pattern.compile("Congratulations, you.ve completed a quest: ?(.+)");
	private static final Pattern PET =
		Pattern.compile("You have a funny feeling like you|You feel something weird sneaking into your backpack");

	@Inject
	private Client client;

	@Inject
	private ItemManager itemManager;

	@Inject
	private BackseatrConfig config;

	@Inject
	private SnapshotManager snapshotManager;

	private final Map<Skill, Integer> lastLevel = new EnumMap<>(Skill.class);
	private boolean lowHpArmed = true;

	// ------------------------------------------------------------------ loot

	@Subscribe
	public void onNpcLootReceived(NpcLootReceived e)
	{
		if (config.autoLoot())
		{
			checkLoot(e.getNpc().getName(), e.getItems());
		}
	}

	@Subscribe
	public void onPlayerLootReceived(PlayerLootReceived e)
	{
		if (config.autoLoot())
		{
			checkLoot(e.getPlayer().getName(), e.getItems());
		}
	}

	private void checkLoot(String source, Collection<ItemStack> items)
	{
		long total = 0;
		long topValue = -1;
		String topName = null;
		for (ItemStack stack : items)
		{
			long value = (long) itemManager.getItemPrice(stack.getId()) * stack.getQuantity();
			total += value;
			if (value > topValue)
			{
				topValue = value;
				topName = itemManager.getItemComposition(stack.getId()).getName();
			}
		}
		if (total >= config.lootValueThreshold())
		{
			fire("expensive_loot", String.format("%s drop worth %,d gp (top item: %s)",
				source == null ? "unknown source" : source, total, topName));
		}
	}

	// ------------------------------------------------------------------ chat-based triggers

	@Subscribe
	public void onChatMessage(ChatMessage e)
	{
		if (e.getType() != ChatMessageType.GAMEMESSAGE)
		{
			return;
		}
		String msg = Text.removeTags(e.getMessage());

		if (config.autoBossKill())
		{
			Matcher m = KILL_COUNT.matcher(msg);
			if (m.find())
			{
				fire("boss_kill", m.group(1) + " (kill count " + m.group(2) + ")");
				return;
			}
		}
		if (config.autoCollectionLog())
		{
			Matcher m = COLLECTION_LOG.matcher(msg);
			if (m.find())
			{
				fire("collection_log", m.group(1));
				return;
			}
		}
		if (config.autoQuest())
		{
			Matcher m = QUEST.matcher(msg);
			if (m.find())
			{
				fire("quest_complete", m.group(1));
				return;
			}
		}
		if (config.autoPet() && PET.matcher(msg).find())
		{
			fire("pet_drop", msg);
		}
	}

	// ------------------------------------------------------------------ other triggers

	@Subscribe
	public void onActorDeath(ActorDeath e)
	{
		if (config.autoDeath() && e.getActor() == client.getLocalPlayer())
		{
			fire("player_death", null);
		}
	}

	@Subscribe
	public void onStatChanged(StatChanged e)
	{
		Skill skill = e.getSkill();
		Integer prev = lastLevel.put(skill, e.getLevel());
		if (config.autoLevelUp() && prev != null && e.getLevel() > prev)
		{
			fire("level_up", skill.getName() + " level " + e.getLevel());
		}
	}

	@Subscribe
	public void onGameTick(GameTick e)
	{
		if (!config.autoLowHp() || client.getGameState() != GameState.LOGGED_IN)
		{
			return;
		}
		int max = client.getRealSkillLevel(Skill.HITPOINTS);
		int cur = client.getBoostedSkillLevel(Skill.HITPOINTS);
		if (max <= 0)
		{
			return;
		}
		int pct = cur * 100 / max;
		if (pct > config.lowHpThresholdPercent())
		{
			lowHpArmed = true;
		}
		else if (lowHpArmed)
		{
			lowHpArmed = false;
			fire("low_hp", cur + "/" + max + " HP");
		}
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged e)
	{
		if (e.getGameState() == GameState.LOGIN_SCREEN)
		{
			lastLevel.clear(); // StatChanged re-fires every skill on login; don't treat that as a level-up
			lowHpArmed = true;
		}
	}

	// ------------------------------------------------------------------ helpers

	private void fire(String type, String detail)
	{
		if (config.autoEnabled())
		{
			snapshotManager.requestAuto(type, detail);
		}
	}
}
