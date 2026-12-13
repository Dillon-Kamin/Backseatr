package com.dilbodius.backseatr;

import static org.junit.Assert.assertEquals;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

public class ContextModeTest
{
	@Test
	public void customFormatsReadableContextAndDropsRequestedFields()
	{
		String json = "{"
			+ "\"schemaVersion\":2,"
			+ "\"meta\":{\"captureId\":\"capture-1\",\"timestamp\":\"ignored\"},"
			+ "\"player\":{\"name\":\"Dilbodius\",\"combatLevel\":123,\"location\":{\"x\":1},"
			+ "\"inInstance\":true,\"animationId\":42,\"interacting\":null,\"moving\":true,"
			+ "\"hitpoints\":{\"current\":0,\"max\":99}},"
			+ "\"skills\":{\"Attack\":{\"level\":99,\"boosted\":100,\"xp\":1234}},"
			+ "\"inventory\":[{\"slot\":0,\"id\":1,\"name\":\"Iron Scimitar\",\"quantity\":1}],"
			+ "\"equipment\":{\"HEAD\":{\"slot\":0,\"id\":2,\"name\":\"Crystal helm\",\"quantity\":1}},"
			+ "\"nearby\":{\"radius\":8,\"npcs\":[{\"name\":\"Guard\",\"id\":3,\"distance\":2,"
			+ "\"combatLevel\":20,\"isDead\":false,\"targetingPlayer\":true}],"
			+ "\"players\":[{\"name\":\"Other player\",\"id\":4,\"distance\":5}],"
			+ "\"objects\":[{\"name\":\"Pillar\",\"id\":5,\"distance\":3}],"
			+ "\"groundItems\":[{\"name\":\"Coins\",\"id\":6,\"quantity\":10,\"distance\":1}]},"
			+ "\"activity\":{\"gameState\":\"LOGGED_IN\",\"inCombatRecently\":true,"
			+ "\"hasHintArrow\":false,\"bankOpen\":false},"
			+ "\"recentEvents\":[{\"type\":\"animation\",\"secondsAgo\":1.0,"
			+ "\"data\":{\"animationId\":42}},{\"type\":\"xp\",\"secondsAgo\":2.5,"
			+ "\"data\":{\"skill\":\"Attack\",\"gained\":10}}]}";

		JsonObject state = new JsonParser().parse(json).getAsJsonObject();

		String expected = "Capture ID: capture-1\n"
			+ "Player:\n"
			+ "  name: Dilbodius\n"
			+ "  combatLevel: 123\n"
			+ "  moving: true\n"
			+ "  hitpoints: current=0, max=99\n"
			+ "Skills:\n"
			+ "  Attack: 100/99\n"
			+ "Inventory: Iron Scimitar x1\n"
			+ "Equipment:\n"
			+ "  HEAD: Crystal helm\n"
			+ "Nearby:\n"
			+ "  NPCs: Guard (2) [isDead: false, targetingPlayer: true]\n"
			+ "  Players: Other player (5)\n"
			+ "  Objects: Pillar (3)\n"
			+ "  Ground items: Coins (1)\n"
			+ "Activity:\n"
			+ "  inCombatRecently: true\n"
			+ "  bankOpen: false\n"
			+ "Recent events:\n"
			+ "  xp (2.5 seconds ago | {\"skill\":\"Attack\",\"gained\":10})";

		assertEquals(expected, ContextMode.CUSTOM.format(state));
	}
}
