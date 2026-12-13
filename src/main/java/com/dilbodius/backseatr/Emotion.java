package com.dilbodius.backseatr;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public enum Emotion
{
	NEUTRAL("WOM_neutral.jpg"),
	HAPPY("WOM_happy.jpg"),
	SMUG("WOM_smug.jpg"),
	ANGRY("WOM_angry.jpg"),
	SURPRISED("WOM_surprised.jpg");

	private static final Pattern TAG_PATTERN = Pattern.compile("^\\s*\\[([A-Za-z_]+)\\]\\s*(.*)$", Pattern.DOTALL);

	private final String resourceName;

	Emotion(String resourceName)
	{
		this.resourceName = resourceName;
	}

	public String getResourceName()
	{
		return resourceName;
	}

	public static Emotion fromString(String value, Emotion fallback)
	{
		if (value == null || value.isBlank())
		{
			return fallback;
		}
		try
		{
			return Emotion.valueOf(value.trim().toUpperCase(Locale.ROOT));
		}
		catch (IllegalArgumentException e)
		{
			return fallback;
		}
	}

	public static final class ParsedMessage
	{
		private final Emotion emotion;
		private final String text;

		public ParsedMessage(Emotion emotion, String text)
		{
			this.emotion = emotion;
			this.text = text;
		}

		public Emotion emotion()
		{
			return emotion;
		}

		public String text()
		{
			return text;
		}
	}

	/**
	 * Extracts a leading "[Emotion]" tag if present and valid.
	 * Otherwise keeps the full text and uses fallbackEmotion.
	 */
	public static ParsedMessage parse(String rawMessage, Emotion fallbackEmotion)
	{
		if (rawMessage == null)
		{
			return new ParsedMessage(fallbackEmotion, "");
		}

		Matcher matcher = TAG_PATTERN.matcher(rawMessage);
		if (!matcher.matches())
		{
			return new ParsedMessage(fallbackEmotion, rawMessage.trim());
		}

		String candidate = matcher.group(1).toUpperCase(Locale.ROOT);
		String remainder = matcher.group(2).trim();

		try
		{
			Emotion parsed = Emotion.valueOf(candidate);
			return new ParsedMessage(parsed, remainder);
		}
		catch (IllegalArgumentException e)
		{
			// Unknown bracketed tag: preserve the original message so nothing is lost
			return new ParsedMessage(fallbackEmotion, rawMessage.trim());
		}
	}
}