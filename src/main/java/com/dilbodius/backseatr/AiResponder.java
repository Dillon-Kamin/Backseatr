package com.dilbodius.backseatr;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Requests a banter reply from a local Ollama model. Expected model output (one line):
 *
 *   [TONE] (short description of what the player is doing) banter message
 *
 * Only the banter goes to the speech bubble. The full exchange (prompts, raw reply, parsed parts,
 * latency) is saved as response.json in the capture folder for later analysis.
 */
@Slf4j
@Singleton
public class AiResponder
{
	private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
	private static final Pattern REPLY_HEADER =
		Pattern.compile("^\\s*\\[\\s*([A-Za-z]+)\\s*\\]\\s*\\(", Pattern.DOTALL);
	private static final Pattern THINK = Pattern.compile("(?s)<think>.*?</think>");
	private static final int MEMORY_CAP = 20;
	private static final int MAX_RAG_TERMS = 4;
	private static final int RAG_CHUNKS_PER_TERM = 2;
	private static final String RAG_ENDPOINT = "http://127.0.0.1:8000/retrieve";

	static final String DEFAULT_SYSTEM_PROMPT = String.join("\n",
		"You are Backseatr, a sharp-eyed, sarcastic backseat gamer watching an Old School RuneScape player over their shoulder.",
		"You are given the reason a snapshot was taken, a JSON dump of the player's game state, and your own recent replies.",
		"",
		"Reply with EXACTLY ONE LINE in this format:",
		"[TONE] (short description of what the player is doing and anything interesting about it) banter message",
		"",
		"Rules:",
		"- TONE must be one of: NEUTRAL, ANGRY, HAPPY, SMUG, SURPRISED. Uppercase, in square brackets.",
		"- The description in parentheses is one short factual sentence based only on the data: where the player is, what they are fighting or training, notable gear, supplies, HP, recent XP or loot. Do not guess beyond the data.",
		"- Preserve parentheses that are part of item or other names inside the description.",
		"- The banter message is 1-2 short sentences spoken directly to the player, in the tone you chose. Make it specific to what is happening right now. Teasing is fine; cruelty is not.",
		"- Choose the tone that fits: SMUG for risky or foolish choices, ANGRY for avoidable mistakes or deaths, HAPPY for good loot or progress, SURPRISED for rare or unexpected events, NEUTRAL when little is happening.",
		"- Do not repeat jokes, phrasing or tones from your recent replies unless the situation really demands it.",
		"- Never mention JSON, fields, snapshots, or that you are an AI. Output nothing except the single line.");

	private static final String RAG_EXTRACT_SYSTEM_PROMPT = String.join("\n",
		 "You extract Old School RuneScape Wiki search terms from a player's live game state.",
		"Output ONLY one line of at most 4 comma-separated wiki page names, most important first.",
		"Prefer the NPC or boss being fought, the skill being trained or the activity, and the location.",
		"Include a piece of gear or an item only if it is the focus of the situation (a rare drop, a special item being used), never a general list of equipment.",
		"Do not explain, do not use brackets, and do not guess anything not in the data."
	);

	static class Parsed
	{
		boolean ok;
		String tone;
		String summary;
		String banter;
	}

	@Inject
	private BackseatrConfig config;

	@Inject
	private BackseatrOverlay overlay;

	@Inject
	private OkHttpClient httpClient;

	@Inject
	private Gson gson;

	private final AtomicBoolean inFlight = new AtomicBoolean();
	private final Deque<String> memory = new ArrayDeque<>();
	private ExecutorService executor;
	private Gson jsonWriter;

	// ------------------------------------------------------------------ lifecycle

	public synchronized void start()
	{
		executor = Executors.newSingleThreadExecutor(r ->
		{
			Thread t = new Thread(r, "backseatr-ai");
			t.setDaemon(true);
			return t;
		});
		jsonWriter = gson.newBuilder().setPrettyPrinting().serializeNulls().create();
	}

	public synchronized void stop()
	{
		if (executor != null)
		{
			executor.shutdownNow();
			executor = null;
		}
		synchronized (memory)
		{
			memory.clear();
		}
		inFlight.set(false);
	}

	// ------------------------------------------------------------------ public API

	public boolean shouldRespond(SnapshotManager.Trigger trigger)
	{
		if (!config.aiEnabled())
		{
			return false;
		}
		switch (trigger)
		{
			case MANUAL:
				return config.aiRespondManual();
			case ROLLING:
				return config.aiRespondRolling();
			case AUTOMATIC:
				return config.aiRespondAutomatic();
			default:
				return false;
		}
	}

	/**
	 * Non-blocking. Skips the request if one is already in flight so replies never pile up.
	 *
	 * @param reasonText human-readable reason the snapshot was taken
	 * @param state      the full snapshot state (read-only here)
	 * @param dir        capture folder; response.json is written here
	 */
	public void requestResponse(String reasonText, JsonObject state, Path dir)
	{
		ExecutorService ex;
		synchronized (this)
		{
			ex = executor;
		}
		if (ex == null || !config.aiEnabled())
		{
			return;
		}
		if (!inFlight.compareAndSet(false, true))
		{
			log.debug("AI request skipped: previous request still in flight");
			return;
		}
		try
		{
			ex.execute(() ->
			{
				try
				{
					run(reasonText, state, dir);
				}
				catch (RuntimeException e)
				{
					log.warn("AI response failed", e);
				}
				finally
				{
					inFlight.set(false);
				}
			});
		}
		catch (RuntimeException e)
		{
			inFlight.set(false);
		}
	}

	// ------------------------------------------------------------------ request/response

	private void run(String reasonText, JsonObject state, Path dir)
	{
		long startMs = System.currentTimeMillis();
		String model = config.aiModel().trim();
		String endpoint = config.aiEndpoint().trim().replaceAll("/+$", "");
		int numCtx = config.aiNumCtx();
		int maxTokens = config.aiMaxTokens();
		int timeout = config.aiTimeoutSeconds();

		OkHttpClient client = httpClient.newBuilder()
			.callTimeout(timeout, TimeUnit.SECONDS)
			.readTimeout(timeout, TimeUnit.SECONDS)
			.build();

		String systemPrompt = loadSystemPrompt();
		List<String> recent = recentReplies();
		String formattedContext = config.aiContextMode().format(state);
		boolean twoPassRag = config.aiTwoPassRag();

		long preSummaryLatencyMs = 0L;
		String extracted = "";
		if (twoPassRag)
		{
			long preStartMs = System.currentTimeMillis();
			extracted = extractWikiSearchQuery(client, endpoint, model, numCtx, reasonText, formattedContext);
			preSummaryLatencyMs = System.currentTimeMillis() - preStartMs;
		}
		List<String> ragTerms = splitRagTerms(extracted);
		boolean hasExtractedTerms = twoPassRag && !ragTerms.isEmpty();
		String ragQuery = hasExtractedTerms
			? String.join(", ", ragTerms)
			: buildDirectRagQuery(reasonText, formattedContext);

		long ragStartMs = System.currentTimeMillis();
		RagResult rag = hasExtractedTerms
			? fetchWikiContext(ragTerms)
			: fetchWikiContext(ragQuery);
		long ragLatencyMs = System.currentTimeMillis() - ragStartMs;

		String userPrompt = buildUserPrompt(recent, reasonText, formattedContext, rag.context);

		JsonObject out = new JsonObject();
		out.addProperty("schemaVersion", 1);
		out.addProperty("model", model);
		out.addProperty("endpoint", endpoint);
		out.addProperty("requestedAt", Instant.ofEpochMilli(startMs).toString());
		out.addProperty("reason", reasonText);
		out.addProperty("contextMode", config.aiContextMode().name());
		out.addProperty("numCtx", numCtx);
		out.addProperty("maxResponseTokens", maxTokens);
		JsonArray memoryUsed = new JsonArray();
		recent.forEach(memoryUsed::add);
		out.add("memoryUsed", memoryUsed);
		out.addProperty("systemPrompt", systemPrompt);
		out.addProperty("userPrompt", userPrompt);
		out.addProperty("twoPassRag", twoPassRag);
		out.addProperty("ragPreSummaryLatencyMs", preSummaryLatencyMs);
		out.addProperty("ragQuery", ragQuery);
		out.addProperty("ragLatencyMs", ragLatencyMs);
		JsonArray ragSources = new JsonArray();
		rag.sources.forEach(ragSources::add);
		out.add("ragSources", ragSources);

		try
		{
			JsonObject req = new JsonObject();
			req.addProperty("model", model);
			req.addProperty("stream", false);
			req.addProperty("keep_alive", "30m");
			JsonArray messages = new JsonArray();
			messages.add(message("system", systemPrompt));
			messages.add(message("user", userPrompt));
			req.add("messages", messages);
			JsonObject opts = new JsonObject();
			opts.addProperty("temperature", config.aiTemperature() / 100.0);
			opts.addProperty("num_predict", maxTokens);
			opts.addProperty("num_ctx", numCtx);
			req.add("options", opts);

			Request request = new Request.Builder()
				.url(endpoint + "/api/chat")
				.post(RequestBody.create(JSON, gson.toJson(req)))
				.build();

			try (Response response = client.newCall(request).execute())
			{
				String body = response.body() != null ? response.body().string() : "";
				if (!response.isSuccessful())
				{
					throw new IOException("HTTP " + response.code() + ": " + body);
				}

				JsonObject resp = new JsonParser().parse(body).getAsJsonObject();
				String content = resp.getAsJsonObject("message").get("content").getAsString();
				content = THINK.matcher(content).replaceAll("").trim();

				Parsed p = parse(content);
				out.addProperty("latencyMs", System.currentTimeMillis() - startMs);
				out.addProperty("rawResponse", content);
				out.addProperty("parseOk", p.ok);
				JsonObject parsed = new JsonObject();
				parsed.addProperty("tone", p.tone);
				parsed.addProperty("summary", p.summary);
				parsed.addProperty("banter", p.banter);
				out.add("parsed", parsed);
				copyStat(resp, out, "total_duration");
				copyStat(resp, out, "load_duration");
				copyStat(resp, out, "prompt_eval_count");
				copyStat(resp, out, "eval_count");

				if (p.banter != null && !p.banter.isEmpty())
				{
					remember(content.replaceAll("\\s+", " "));
					overlay.enqueue(toOverlayMessage(p, config.defaultEmotion()));
				}
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("Ollama request failed: {}", e.toString());
			out.addProperty("latencyMs", System.currentTimeMillis() - startMs);
			out.addProperty("error", e.toString());
		}

		// blank fields for manually grading the model later
		JsonObject review = new JsonObject();
		review.add("tone", null);
		review.add("summary", null);
		review.add("banter", null);
		out.add("review", review);

		writeResponseFile(dir, out);
	}

	private static JsonObject message(String role, String content)
	{
		JsonObject m = new JsonObject();
		m.addProperty("role", role);
		m.addProperty("content", content);
		return m;
	}

	private static void copyStat(JsonObject from, JsonObject to, String key)
	{
		JsonElement e = from.get(key);
		if (e != null && e.isJsonPrimitive())
		{
			to.add(key, e);
		}
	}

	private String buildUserPrompt(List<String> recent, String reasonText, String context, String wikiContext)
	{
		StringBuilder sb = new StringBuilder();
		if (!recent.isEmpty())
		{
			sb.append("Your recent replies (oldest first):\n");
			for (int i = 0; i < recent.size(); i++)
			{
				sb.append(i + 1).append(". ").append(recent.get(i)).append('\n');
			}
			sb.append('\n');
		}
		sb.append("Why this snapshot was taken: ").append(reasonText).append("\n\n");
		if (wikiContext != null && !wikiContext.isEmpty())
		{
			sb.append("Relevant OSRS Wiki Reference (background facts only; do not mention the wiki):\n")
				.append(wikiContext)
				.append("\n\n");
		}
		sb.append("Current game state:\n").append(context);
		return sb.toString();
	}

	// ------------------------------------------------------------------ parsing + memory

	static Parsed parse(String content)
	{
		Parsed p = new Parsed();
		Matcher m = REPLY_HEADER.matcher(content);
		if (m.find())
		{
			int summaryStart = m.end();
			int depth = 1;
			for (int i = summaryStart; i < content.length(); i++)
			{
				char c = content.charAt(i);
				if (c == '(')
				{
					depth++;
				}
				else if (c == ')' && --depth == 0)
				{
					String banter = content.substring(i + 1).trim();
					if (!banter.isEmpty())
					{
						p.ok = true;
						p.tone = m.group(1).toUpperCase();
						p.summary = content.substring(summaryStart, i).trim();
						p.banter = banter;
						return p;
					}
					break;
				}
			}
		}

		// Model ignored the format: show the raw text rather than nothing
		p.ok = false;
		p.banter = content.trim();
		return p;
	}

	static String toOverlayMessage(Parsed parsed, Emotion fallbackEmotion)
	{
		if (!parsed.ok)
		{
			return parsed.banter;
		}

		Emotion emotion = Emotion.fromString(parsed.tone, fallbackEmotion);
		return "[" + emotion.name() + "] " + parsed.banter;
	}

	private List<String> recentReplies()
	{
		int keep = config.aiMemoryCount();
		synchronized (memory)
		{
			List<String> all = new ArrayList<>(memory);
			if (keep <= 0)
			{
				return new ArrayList<>();
			}
			return new ArrayList<>(all.subList(Math.max(0, all.size() - keep), all.size()));
		}
	}

	private void remember(String line)
	{
		synchronized (memory)
		{
			memory.addLast(line);
			while (memory.size() > MEMORY_CAP)
			{
				memory.removeFirst();
			}
		}
	}

	// ------------------------------------------------------------------ files

	/** Re-read on every request, so editing the prompt file takes effect without a restart. */
	private String loadSystemPrompt()
	{
		try
		{
			Path file = Paths.get(config.aiSystemPromptFile().trim());
			if (!Files.exists(file))
			{
				if (file.getParent() != null)
				{
					Files.createDirectories(file.getParent());
				}
				Files.write(file, DEFAULT_SYSTEM_PROMPT.getBytes(StandardCharsets.UTF_8));
			}
			String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim();
			return text.isEmpty() ? DEFAULT_SYSTEM_PROMPT : text;
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("Couldn't read system prompt file, using default", e);
			return DEFAULT_SYSTEM_PROMPT;
		}
	}

	private void writeResponseFile(Path dir, JsonObject out)
	{
		try
		{
			Files.createDirectories(dir);
			Files.write(dir.resolve("response.json"), jsonWriter.toJson(out).getBytes(StandardCharsets.UTF_8));
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("Failed to write response.json", e);
		}
	}

	// ------------------------------------------------------------------ RAG

	static List<String> splitRagTerms(String extracted)
	{
		List<String> terms = new ArrayList<>();
		if (extracted == null || extracted.isBlank())
		{
			return terms;
		}

		for (String term : extracted.split(","))
		{
			String trimmed = term.trim();
			if (!trimmed.isEmpty())
			{
				terms.add(trimmed);
				if (terms.size() == MAX_RAG_TERMS)
				{
					break;
				}
			}
		}
		return terms;
	}

	private RagResult fetchWikiContext(List<String> terms)
	{
		List<String> contexts = new ArrayList<>();
		List<String> sources = new ArrayList<>();
		for (String term : terms)
		{
			RagResult result = fetchWikiContext(term, RAG_CHUNKS_PER_TERM);
			if (!result.context.isEmpty())
			{
				contexts.add("[" + term + "]\n" + result.context);
			}
			sources.addAll(result.sources);
		}
		return new RagResult(String.join("\n\n", contexts), sources);
	}

	private static class RagResult
	{
		final String context;
		final List<String> sources;

		RagResult(String context, List<String> sources)
		{
			this.context = context;
			this.sources = sources;
		}
	}

	private String extractWikiSearchQuery(
		OkHttpClient client,
		String endpoint,
		String model,
		int numCtx,
		String reasonText,
		String formattedContext)
	{
		String extractUser = "Trigger: " + reasonText + "\n\nGame state:\n" + formattedContext;

		try
		{
			JsonObject req = new JsonObject();
			req.addProperty("model", model);
			req.addProperty("stream", false);
			req.addProperty("keep_alive", "30m");

			JsonArray messages = new JsonArray();
			messages.add(message("system", RAG_EXTRACT_SYSTEM_PROMPT));
			messages.add(message("user", extractUser));
			req.add("messages", messages);

			JsonObject opts = new JsonObject();
			opts.addProperty("temperature", 0.1);
			opts.addProperty("num_predict", 45);
			opts.addProperty("num_ctx", numCtx);
			req.add("options", opts);

			Request request = new Request.Builder()
				.url(endpoint + "/api/chat")
				.post(RequestBody.create(JSON, gson.toJson(req)))
				.build();

			try (Response response = client.newCall(request).execute())
			{
				if (!response.isSuccessful() || response.body() == null)
				{
					log.debug("RAG pre-summary returned HTTP {}", response.code());
					return "";
				}

				JsonObject resp = new JsonParser().parse(response.body().string()).getAsJsonObject();
				String content = resp.getAsJsonObject("message").get("content").getAsString();
				return THINK.matcher(content).replaceAll("").replaceAll("\\s+", " ").trim();
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("Pre-summary extraction failed: {}", e.toString());
			return "";
		}
	}

	private String buildDirectRagQuery(String reasonText, String formattedContext)
	{
		StringBuilder sb = new StringBuilder();
		if (reasonText != null && !reasonText.isBlank())
		{
			sb.append("Event: ").append(reasonText.trim()).append("\n");
		}
		if (formattedContext != null && !formattedContext.isBlank())
		{
			sb.append(formattedContext.trim());
		}
		String query = sb.toString().trim();

		// Cap length so embedding latency stays fast and focused on the top context lines
		return query.length() > 1000 ? query.substring(0, 1000) : query;
	}

	private RagResult fetchWikiContext(String searchQuery)
	{
		return fetchWikiContext(searchQuery, 3);
	}

	private RagResult fetchWikiContext(String searchQuery, int topK)
	{
		if (searchQuery == null || searchQuery.isBlank())
		{
			return new RagResult("", List.of());
		}

		try
		{
			JsonObject payload = new JsonObject();
			payload.addProperty("query", searchQuery);
			payload.addProperty("top_k", topK);

			OkHttpClient ragClient = httpClient.newBuilder()
				.connectTimeout(500, TimeUnit.MILLISECONDS)
				.callTimeout(2, TimeUnit.SECONDS)
				.readTimeout(2, TimeUnit.SECONDS)
				.build();

			Request request = new Request.Builder()
				.url(RAG_ENDPOINT)
				.post(RequestBody.create(JSON, gson.toJson(payload)))
				.build();

			try (Response response = ragClient.newCall(request).execute())
			{
				if (!response.isSuccessful() || response.body() == null)
				{
					log.debug("RAG server returned HTTP {}", response.code());
					return new RagResult("", List.of());
				}

				JsonObject json = new JsonParser().parse(response.body().string()).getAsJsonObject();
				String context = json.has("context") ? json.get("context").getAsString() : "";
				List<String> sources = new ArrayList<>();
				if (json.has("sources") && json.get("sources").isJsonArray())
				{
					for (JsonElement el : json.getAsJsonArray("sources"))
					{
						sources.add(el.getAsString());
					}
				}
				return new RagResult(context, sources);
			}
		}
		catch (IOException | RuntimeException e)
		{
			// Fail open: if rag_server.py isn't running, continue without wiki context
			log.debug("RAG lookup skipped: {}", e.toString());
			return new RagResult("", List.of());
		}
	}
}