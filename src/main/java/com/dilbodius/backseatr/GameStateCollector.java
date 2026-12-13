package com.dilbodius.backseatr;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Actor;
import net.runelite.api.Client;
import net.runelite.api.Constants;
import net.runelite.api.EquipmentInventorySlot;
import net.runelite.api.GameObject;
import net.runelite.api.InventoryID;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.NPC;
import net.runelite.api.ObjectComposition;
import net.runelite.api.Player;
import net.runelite.api.Scene;
import net.runelite.api.Skill;
import net.runelite.api.Tile;
import net.runelite.api.TileItem;
import net.runelite.api.WorldView;
import net.runelite.api.coords.LocalPoint;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.widgets.ComponentID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.game.ItemManager;

/**
 * Builds the state.json payload. MUST be called on the client thread.
 * This is schema v1 - expect it to evolve once you've looked at real snapshots.
 */
@Singleton
public class GameStateCollector
{
	public static final int SCHEMA_VERSION = 2;
	private static final DateTimeFormatter ISO_LOCAL = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

	@Inject
	private Client client;

	@Inject
	private ItemManager itemManager;

	@Inject
	private BackseatrConfig config;

	@Inject
	private RecentEventTracker tracker;

	public JsonObject collect(String captureId, int snapshotIndex, Instant now)
	{
		Player me = client.getLocalPlayer();
		WorldPoint wp = me.getWorldLocation();
		long nowMs = now.toEpochMilli();

		JsonObject root = new JsonObject();
		root.addProperty("schemaVersion", SCHEMA_VERSION);
		root.add("meta", meta(captureId, snapshotIndex, now));
		root.add("player", player(me, wp));
		root.add("skills", skills());
		root.add("inventory", container(client.getItemContainer(InventoryID.INVENTORY)));
		root.add("equipment", equipment(client.getItemContainer(InventoryID.EQUIPMENT)));
		root.add("nearby", nearby(me, wp));
		root.add("activity", activity(me, nowMs));
		root.add("recentEvents", tracker.recentEvents(nowMs));
		return root;
	}

	// ------------------------------------------------------------------ sections

	private JsonObject meta(String captureId, int snapshotIndex, Instant now)
	{
		JsonObject o = new JsonObject();
		o.addProperty("captureId", captureId);
		o.addProperty("snapshotIndex", snapshotIndex);
		o.addProperty("timestamp", ZonedDateTime.ofInstant(now, ZoneId.systemDefault()).format(ISO_LOCAL));
		o.addProperty("epochMs", now.toEpochMilli());
		o.addProperty("world", client.getWorld());
		return o;
	}

	private JsonObject player(Player me, WorldPoint wp)
	{
		JsonObject o = new JsonObject();
		o.addProperty("name", me.getName());
		o.addProperty("combatLevel", me.getCombatLevel());
		o.addProperty("totalLevel", client.getTotalLevel());
		o.add("location", point(wp));
		o.addProperty("regionId", WorldPoint.fromLocalInstance(client, me.getLocalLocation()).getRegionID());
		o.addProperty("inInstance", client.isInInstancedRegion());
		o.addProperty("animationId", me.getAnimation());
		o.addProperty("moving", me.getPoseAnimation() != me.getIdlePoseAnimation());
		o.addProperty("overheadText", me.getOverheadText());
		o.add("interacting", actor(me.getInteracting()));

		o.add("hitpoints", stat(Skill.HITPOINTS));
		o.add("prayer", stat(Skill.PRAYER));
		// getEnergy() is 0-10000 on current API versions; if you see values 0-100, drop the /100.0
		o.addProperty("runEnergyPercent", client.getEnergy() / 100.0);
		o.addProperty("weight", client.getWeight());
		return o;
	}

	private JsonObject stat(Skill skill)
	{
		JsonObject o = new JsonObject();
		o.addProperty("current", client.getBoostedSkillLevel(skill));
		o.addProperty("max", client.getRealSkillLevel(skill));
		return o;
	}

	private JsonObject skills()
	{
		JsonObject skills = new JsonObject();
		for (Skill s : Skill.values())
		{
			if (s == Skill.OVERALL)
			{
				continue;
			}
			JsonObject o = new JsonObject();
			o.addProperty("level", client.getRealSkillLevel(s));
			o.addProperty("boosted", client.getBoostedSkillLevel(s));
			o.addProperty("xp", client.getSkillExperience(s));
			skills.add(s.getName(), o);
		}
		return skills;
	}

	private JsonArray container(ItemContainer c)
	{
		JsonArray arr = new JsonArray();
		if (c == null)
		{
			return arr;
		}
		Item[] items = c.getItems();
		for (int i = 0; i < items.length; i++)
		{
			if (items[i].getId() > 0)
			{
				arr.add(item(items[i], i));
			}
		}
		return arr;
	}

	private JsonObject equipment(ItemContainer c)
	{
		JsonObject o = new JsonObject();
		if (c == null)
		{
			return o;
		}
		Item[] items = c.getItems();
		for (EquipmentInventorySlot slot : EquipmentInventorySlot.values())
		{
			int idx = slot.getSlotIdx();
			if (idx < items.length && items[idx].getId() > 0)
			{
				o.add(slot.name(), item(items[idx], idx));
			}
		}
		return o;
	}

	private JsonObject item(Item item, int slot)
	{
		JsonObject o = new JsonObject();
		o.addProperty("slot", slot);
		o.addProperty("id", item.getId());
		o.addProperty("name", itemManager.getItemComposition(item.getId()).getName());
		o.addProperty("quantity", item.getQuantity());
		return o;
	}

	private JsonObject nearby(Player me, WorldPoint myPoint)
	{
		int radius = config.nearbyRadius();
		int max = config.maxNearbyEntities();
		WorldView wv = client.getTopLevelWorldView();

		List<JsonObject> npcs = new ArrayList<>();
		for (NPC npc : wv.npcs())
		{
			if (npc == null || npc.getName() == null)
			{
				continue;
			}
			int d = npc.getWorldLocation().distanceTo(myPoint);
			if (d > radius)
			{
				continue;
			}
			JsonObject o = new JsonObject();
			o.addProperty("name", npc.getName());
			o.addProperty("id", npc.getId());
			o.addProperty("combatLevel", npc.getCombatLevel());
			o.addProperty("distance", d);
			o.addProperty("animationId", npc.getAnimation());
			o.addProperty("isDead", npc.isDead());
			o.addProperty("targetingPlayer", npc.getInteracting() == me);
			o.addProperty("healthRatio", npc.getHealthRatio());
			o.addProperty("healthScale", npc.getHealthScale());
			npcs.add(o);
		}

		List<JsonObject> players = new ArrayList<>();
		for (Player p : wv.players())
		{
			if (p == null || p == me || p.getName() == null)
			{
				continue;
			}
			int d = p.getWorldLocation().distanceTo(myPoint);
			if (d > radius)
			{
				continue;
			}
			JsonObject o = new JsonObject();
			o.addProperty("name", p.getName());
			o.addProperty("combatLevel", p.getCombatLevel());
			o.addProperty("distance", d);
			o.addProperty("animationId", p.getAnimation());
			players.add(o);
		}

		List<JsonObject> objects = new ArrayList<>();
		List<JsonObject> groundItems = new ArrayList<>();
		scanTiles(wv, me, myPoint, radius, objects, groundItems);

		JsonObject o = new JsonObject();
		o.addProperty("radius", radius);
		o.add("npcs", sortedCapped(npcs, max));
		o.add("players", sortedCapped(players, max));
		o.add("objects", sortedCapped(objects, max));
		o.add("groundItems", sortedCapped(groundItems, max));
		return o;
	}

	private void scanTiles(WorldView wv, Player me, WorldPoint myPoint, int radius,
		List<JsonObject> objects, List<JsonObject> groundItems)
	{
		Scene scene = wv.getScene();
		Tile[][][] tiles = scene.getTiles();
		int plane = wv.getPlane();
		LocalPoint lp = me.getLocalLocation();
		int sx = lp.getSceneX();
		int sy = lp.getSceneY();

		for (int x = Math.max(0, sx - radius); x <= Math.min(Constants.SCENE_SIZE - 1, sx + radius); x++)
		{
			for (int y = Math.max(0, sy - radius); y <= Math.min(Constants.SCENE_SIZE - 1, sy + radius); y++)
			{
				Tile t = tiles[plane][x][y];
				if (t == null)
				{
					continue;
				}
				int d = t.getWorldLocation().distanceTo(myPoint);

				for (GameObject go : t.getGameObjects())
				{
					// Multi-tile objects appear on several tiles; only count their min-corner tile
					if (go == null || !go.getSceneMinLocation().equals(t.getSceneLocation()))
					{
						continue;
					}
					addObject(objects, go.getId(), d, t);
				}
				if (t.getWallObject() != null)
				{
					addObject(objects, t.getWallObject().getId(), d, t);
				}
				if (t.getGroundObject() != null)
				{
					addObject(objects, t.getGroundObject().getId(), d, t);
				}

				List<TileItem> items = t.getGroundItems();
				if (items != null)
				{
					for (TileItem ti : items)
					{
						JsonObject o = new JsonObject();
						o.addProperty("id", ti.getId());
						o.addProperty("name", itemManager.getItemComposition(ti.getId()).getName());
						o.addProperty("quantity", ti.getQuantity());
						o.addProperty("distance", d);
						groundItems.add(o);
					}
				}
			}
		}
	}

	private void addObject(List<JsonObject> out, int id, int distance, Tile tile)
	{
		ObjectComposition oc = client.getObjectDefinition(id);
		if (oc == null)
		{
			return;
		}
		if (oc.getImpostorIds() != null)
		{
			ObjectComposition imp = oc.getImpostor();
			if (imp != null)
			{
				oc = imp;
			}
		}
		String name = oc.getName();
		if (name == null || name.equals("null"))
		{
			return;
		}
		JsonObject o = new JsonObject();
		o.addProperty("name", name);
		o.addProperty("id", id);
		o.addProperty("distance", distance);
		out.add(o);
	}

	private JsonObject activity(Player me, long nowMs)
	{
		JsonObject o = new JsonObject();
		o.addProperty("gameState", client.getGameState().name());
		o.addProperty("inCombatRecently", tracker.inCombatRecently(nowMs));
		o.addProperty("hasHintArrow", client.hasHintArrow());
		o.addProperty("bankOpen", widgetOpen(ComponentID.BANK_CONTAINER));
		return o;
	}

	// ------------------------------------------------------------------ helpers

	private boolean widgetOpen(int componentId)
	{
		Widget w = client.getWidget(componentId);
		return w != null && !w.isHidden();
	}

	private static JsonObject point(WorldPoint wp)
	{
		JsonObject o = new JsonObject();
		o.addProperty("x", wp.getX());
		o.addProperty("y", wp.getY());
		o.addProperty("plane", wp.getPlane());
		return o;
	}

	private static JsonElement actor(Actor a)
	{
		if (a == null)
		{
			return JsonNull.INSTANCE;
		}
		JsonObject o = new JsonObject();
		o.addProperty("name", a.getName());
		if (a instanceof NPC)
		{
			o.addProperty("kind", "npc");
			o.addProperty("id", ((NPC) a).getId());
		}
		else
		{
			o.addProperty("kind", "player");
		}
		o.addProperty("combatLevel", a.getCombatLevel());
		o.addProperty("healthRatio", a.getHealthRatio());
		o.addProperty("healthScale", a.getHealthScale());
		return o;
	}

	private static JsonArray sortedCapped(List<JsonObject> list, int max)
	{
		list.sort(Comparator.comparingInt(o -> o.get("distance").getAsInt()));
		JsonArray arr = new JsonArray();
		for (int i = 0; i < Math.min(max, list.size()); i++)
		{
			arr.add(list.get(i));
		}
		return arr;
	}
}