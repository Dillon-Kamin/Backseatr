package com.dilbodius.backseatr;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.Map;

/**
 * How the snapshot state is turned into the text the model sees. Add new modes here to experiment
 * with different context sizes/shapes; the setting is exposed in the config panel automatically.
 */
public enum ContextMode
{
	/** The entire state.json, compact. */
	FULL("Full")
	{
		@Override
		public String format(JsonObject state)
		{
			return state.toString();
		}
	},

	/** Drops the skills block and meta, and caps each nearby list at 10 entries. */
	TRIMMED("Trimmed")
	{
		@Override
		public String format(JsonObject state)
		{
			JsonObject copy = state.deepCopy();
			copy.remove("skills");
			copy.remove("meta");
			JsonObject nearby = copy.has("nearby") ? copy.getAsJsonObject("nearby") : null;
			if (nearby != null)
			{
				for (String key : new String[]{"npcs", "players", "objects", "groundItems"})
				{
					JsonArray arr = nearby.has(key) ? nearby.getAsJsonArray(key) : null;
					if (arr != null && arr.size() > 10)
					{
						JsonArray capped = new JsonArray();
						for (int i = 0; i < 10; i++)
						{
							capped.add(arr.get(i));
						}
						nearby.add(key, capped);
					}
				}
			}
			return copy.toString();
		}
	},

	CUSTOM("Custom")
	{
		@Override
		public String format(JsonObject state)
		{
			StringBuilder out = new StringBuilder();
			JsonObject meta = object(state, "meta");
			if (meta != null && meta.has("captureId"))
			{
				line(out, "Capture ID: " + readable(meta.get("captureId")));
			}

			section(out, "Player");
			JsonObject player = object(state, "player");
			if (player != null)
			{
				for (Map.Entry<String, JsonElement> entry : player.entrySet())
				{
					String key = entry.getKey();
					if (!key.equals("location") && !key.equals("inInstance")
						&& !key.equals("animationId") && !key.equals("interacting"))
					{
						line(out, "  " + key + ": " + readable(entry.getValue()));
					}
				}
			}

			section(out, "Skills");
			JsonObject skills = object(state, "skills");
			if (skills != null)
			{
				for (Map.Entry<String, JsonElement> entry : skills.entrySet())
				{
					JsonObject skill = entry.getValue().isJsonObject()
						? entry.getValue().getAsJsonObject() : null;
					if (skill != null)
					{
						line(out, "  " + entry.getKey() + ": "
							+ readable(skill.get("boosted")) + "/" + readable(skill.get("level")));
					}
				}
			}

			appendItems(out, "Inventory", array(state, "inventory"));

			section(out, "Equipment");
			JsonObject equipment = object(state, "equipment");
			if (equipment == null || equipment.size() == 0)
			{
				line(out, "  none");
			}
			else
			{
				for (Map.Entry<String, JsonElement> entry : equipment.entrySet())
				{
					JsonObject item = entry.getValue().isJsonObject()
						? entry.getValue().getAsJsonObject() : null;
					if (item != null)
					{
						line(out, "  " + entry.getKey() + ": " + readable(item.get("name")));
					}
				}
			}

			section(out, "Nearby");
			JsonObject nearby = object(state, "nearby");
			appendNearby(out, nearby, "npcs", "NPCs", true);
			appendNearby(out, nearby, "players", "Players", false);
			appendNearby(out, nearby, "objects", "Objects", false);
			appendNearby(out, nearby, "groundItems", "Ground items", false);

			section(out, "Activity");
			JsonObject activity = object(state, "activity");
			appendField(out, activity, "inCombatRecently");
			appendField(out, activity, "bankOpen");

			section(out, "Recent events");
			JsonArray events = array(state, "recentEvents");
			if (events == null || events.size() == 0)
			{
				line(out, "  none");
			}
			else
			{
				boolean hasNonAnimationEvent = false;
				for (JsonElement element : events)
				{
					if (!element.isJsonObject())
					{
						continue;
					}
					JsonObject event = element.getAsJsonObject();
					String type = readable(event.get("type"));
					if (type.equalsIgnoreCase("animation"))
					{
						continue;
					}
					hasNonAnimationEvent = true;
					line(out, "  " + type + " (" + readable(event.get("secondsAgo"))
						+ " seconds ago | " + event.get("data") + ")");
				}
				if (!hasNonAnimationEvent)
				{
					line(out, "  none");
				}
			}

			return out.toString().trim();
		}
	};

	private final String label;

	ContextMode(String label)
	{
		this.label = label;
	}

	public abstract String format(JsonObject state);

	private static JsonObject object(JsonObject parent, String key)
	{
		if (parent == null || !parent.has(key) || !parent.get(key).isJsonObject())
		{
			return null;
		}
		return parent.getAsJsonObject(key);
	}

	private static JsonArray array(JsonObject parent, String key)
	{
		if (parent == null || !parent.has(key) || !parent.get(key).isJsonArray())
		{
			return null;
		}
		return parent.getAsJsonArray(key);
	}

	private static void appendItems(StringBuilder out, String title, JsonArray items)
	{
		StringBuilder values = new StringBuilder();
		if (items != null)
		{
			for (JsonElement element : items)
			{
				if (!element.isJsonObject())
				{
					continue;
				}
				JsonObject item = element.getAsJsonObject();
				if (values.length() > 0)
				{
					values.append(", ");
				}
				values.append(readable(item.get("name")));
				values.append(" x").append(readable(item.get("quantity")));
			}
		}
		line(out, title + ": " + (values.length() == 0 ? "none" : values));
	}

	private static void appendNearby(StringBuilder out, JsonObject nearby, String key, String title,
		boolean npc)
	{
		JsonArray entries = array(nearby, key);
		StringBuilder values = new StringBuilder();
		if (entries != null)
		{
			for (JsonElement element : entries)
			{
				if (!element.isJsonObject())
				{
					continue;
				}
				JsonObject entry = element.getAsJsonObject();
				if (values.length() > 0)
				{
					values.append("; ");
				}
				values.append(readable(entry.get("name")))
					.append(" (").append(readable(entry.get("distance"))).append(")");
				if (npc && (entry.has("isDead") || entry.has("targetingPlayer")))
				{
					values.append(" [");
					if (entry.has("isDead"))
					{
						values.append("isDead: ").append(readable(entry.get("isDead")));
					}
					if (entry.has("isDead") && entry.has("targetingPlayer"))
					{
						values.append(", ");
					}
					if (entry.has("targetingPlayer"))
					{
						values.append("targetingPlayer: ").append(readable(entry.get("targetingPlayer")));
					}
					values.append("]");
				}
			}
		}
		line(out, "  " + title + ": " + (values.length() == 0 ? "none" : values));
	}

	private static void appendField(StringBuilder out, JsonObject object, String key)
	{
		if (object != null && object.has(key))
		{
			line(out, "  " + key + ": " + readable(object.get(key)));
		}
	}

	private static void section(StringBuilder out, String title)
	{
		line(out, title + ":");
	}

	private static void line(StringBuilder out, String value)
	{
		if (out.length() > 0)
		{
			out.append('\n');
		}
		out.append(value);
	}

	private static String readable(JsonElement value)
	{
		if (value == null || value.isJsonNull())
		{
			return "null";
		}
		if (value.isJsonPrimitive())
		{
			JsonPrimitive primitive = value.getAsJsonPrimitive();
			return primitive.isString() ? primitive.getAsString() : primitive.toString();
		}
		if (value.isJsonObject())
		{
			StringBuilder result = new StringBuilder();
			for (Map.Entry<String, JsonElement> entry : value.getAsJsonObject().entrySet())
			{
				if (result.length() > 0)
				{
					result.append(", ");
				}
				result.append(entry.getKey()).append("=").append(readable(entry.getValue()));
			}
			return result.toString();
		}
		return value.toString();
	}

	@Override
	public String toString()
	{
		return label;
	}
}
