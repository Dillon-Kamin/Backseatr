package com.dilbodius.backseatr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

public class AiResponderTest
{
	@Test
	public void parsesParenthesesInsideSummary()
	{
		AiResponder.Parsed parsed = AiResponder.parse(
			"[HAPPY] (You are wielding the Blade of Saeldor (c) while training.) Nice upgrade!");

		assertTrue(parsed.ok);
		assertEquals("HAPPY", parsed.tone);
		assertEquals("You are wielding the Blade of Saeldor (c) while training.", parsed.summary);
		assertEquals("Nice upgrade!", parsed.banter);
	}

	@Test
	public void forwardsParsedEmotionToOverlay()
	{
		AiResponder.Parsed parsed = AiResponder.parse("[ANGRY] (You died.) That was avoidable!");

		Emotion.ParsedMessage message = Emotion.parse(
			AiResponder.toOverlayMessage(parsed, Emotion.NEUTRAL),
			Emotion.NEUTRAL);

		assertEquals(Emotion.ANGRY, message.emotion());
		assertEquals("That was avoidable!", message.text());
	}

	@Test
	public void splitsExtractedTermsAndCapsAtFour()
	{
		assertEquals(
			Arrays.asList("Vorkath", "Dragon Slayer II", "Lunar Isle", "Antifire potion"),
			AiResponder.splitRagTerms(" Vorkath, , Dragon Slayer II, Lunar Isle, Antifire potion, ignored"));
		assertEquals(Collections.emptyList(), AiResponder.splitRagTerms(" , "));
	}
}
