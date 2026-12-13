package com.dilbodius.backseatr;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Actor;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Hitsplat;
import net.runelite.api.Player;
import net.runelite.api.Skill;
import net.runelite.api.events.AnimationChanged;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.StatChanged;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.NpcLootReceived;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStack;
import net.runelite.client.util.Text;

/**
 * Keeps a rolling buffer of recent happenings (chat, XP, loot, animations, hits) so a snapshot can
 * include the "delta" context, not just a still frame. Registered on the EventBus by the plugin.
 */
@Singleton
public class RecentEventTracker
{
	private static final long RETAIN_MS = 10 * 60_000L;
	private static final int MAX_STORED = 2000;
	private static final int MAX_PER_NONCHAT_TYPE = 25;
	private static final long COMBAT_WINDOW_MS = 10_000L;

	private static class Event
	{
		final long ts;
		final String type;
		final JsonObject data;

		Event(long ts, String type, JsonObject data)
		{
			this.ts = ts;
			this.type = type;
			this.data = data;
		}
	}

	@Inject
	private Client client;

	@Inject
	private ItemManager itemManager;

	@Inject
	private BackseatrConfig config;

	private final Deque<Event> events = new ArrayDeque<>();
	private final Map<Skill, Integer> lastXp = new EnumMap<>(Skill.class);
	private long lastCombatMs;

	// ------------------------------------------------------------------ event handlers

	@Subscribe
	public void onChatMessage(ChatMessage e)
	{
		ChatMessageType t = e.getType();
		if (config.maxChatMessages() <= 0 || !chatAllowed(t))
		{
			return;
		}
		JsonObject d = new JsonObject();
		d.addProperty("channel", t.name());
		String name = e.getName();
		if (name != null && !name.isEmpty())
		{
			d.addProperty("sender", Text.removeTags(name));
		}
		d.addProperty("message", Text.removeTags(e.getMessage()));
		add("chat", d);
	}

	@Subscribe
	public void onStatChanged(StatChanged e)
	{
		Skill skill = e.getSkill();
		int xp = e.getXp();
		Integer prev;
		synchronized (this)
		{
			prev = lastXp.put(skill, xp);
		}
		if (prev != null && xp > prev)
		{
			JsonObject d = new JsonObject();
			d.addProperty("skill", skill.getName());
			d.addProperty("gained", xp - prev);
			d.addProperty("totalXp", xp);
			d.addProperty("level", e.getLevel());
			add("xp", d);
		}
	}

	@Subscribe
	public void onNpcLootReceived(NpcLootReceived e)
	{
		JsonArray items = new JsonArray();
		for (ItemStack stack : e.getItems())
		{
			JsonObject item = new JsonObject();
			item.addProperty("id", stack.getId());
			item.addProperty("name", itemManager.getItemComposition(stack.getId()).getName());
			item.addProperty("quantity", stack.getQuantity());
			items.add(item);
		}
		JsonObject d = new JsonObject();
		d.addProperty("source", e.getNpc().getName());
		d.add("items", items);
		add("loot", d);
	}

	@Subscribe
	public void onAnimationChanged(AnimationChanged e)
	{
		if (e.getActor() != client.getLocalPlayer())
		{
			return;
		}
		JsonObject d = new JsonObject();
		d.addProperty("animationId", e.getActor().getAnimation());
		add("animation", d);
	}

	@Subscribe
	public void onHitsplatApplied(HitsplatApplied e)
	{
		Actor actor = e.getActor();
		Hitsplat h = e.getHitsplat();
		Player me = client.getLocalPlayer();
		if (actor == null || me == null)
		{
			return;
		}

		JsonObject d = new JsonObject();
		d.addProperty("amount", h.getAmount());
		if (actor == me)
		{
			d.addProperty("direction", "taken");
		}
		else if (h.isMine())
		{
			d.addProperty("direction", "dealt");
			d.addProperty("target", actor.getName());
		}
		else
		{
			return;
		}
		synchronized (this)
		{
			lastCombatMs = System.currentTimeMillis();
		}
		add("hitsplat", d);
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged e)
	{
		if (e.getGameState() == GameState.LOGIN_SCREEN)
		{
			synchronized (this)
			{
				lastXp.clear();
			}
		}
	}

	// ------------------------------------------------------------------ queries

	public synchronized boolean inCombatRecently(long nowMs)
	{
		return nowMs - lastCombatMs <= COMBAT_WINDOW_MS;
	}

	public synchronized JsonArray recentEvents(long nowMs)
	{
		long cutoff = nowMs - config.recentEventWindowSeconds() * 1000L;
		Map<String, Integer> counts = new HashMap<>();
		List<Event> picked = new ArrayList<>();

		Iterator<Event> it = events.descendingIterator();
		while (it.hasNext())
		{
			Event e = it.next();
			if (e.ts < cutoff)
			{
				break;
			}
			int limit = e.type.equals("chat") ? config.maxChatMessages() : MAX_PER_NONCHAT_TYPE;
			if (counts.merge(e.type, 1, Integer::sum) > limit)
			{
				continue;
			}
			picked.add(e);
		}
		Collections.reverse(picked);

		JsonArray arr = new JsonArray();
		for (Event e : picked)
		{
			JsonObject o = new JsonObject();
			o.addProperty("type", e.type);
			o.addProperty("secondsAgo", Math.round((nowMs - e.ts) / 100.0) / 10.0);
			o.add("data", e.data);
			arr.add(o);
		}
		return arr;
	}

	// ------------------------------------------------------------------ internals

	private synchronized void add(String type, JsonObject data)
	{
		long now = System.currentTimeMillis();
		events.addLast(new Event(now, type, data));
		while (!events.isEmpty()
			&& (events.size() > MAX_STORED || now - events.peekFirst().ts > RETAIN_MS))
		{
			events.removeFirst();
		}
	}

	private boolean chatAllowed(ChatMessageType t)
	{
		switch (t)
		{
			case GAMEMESSAGE:
				return config.chatGame();
			case PUBLICCHAT:
			case MODCHAT:
				return config.chatPublic();
			case PRIVATECHAT:
			case PRIVATECHATOUT:
			case MODPRIVATECHAT:
				return config.chatPrivate();
			case FRIENDSCHAT:
				return config.chatFriends();
			case CLAN_CHAT:
			case CLAN_GUEST_CHAT:
			case CLAN_GIM_CHAT:
				return config.chatClan();
			default:
				return false;
		}
	}
}
