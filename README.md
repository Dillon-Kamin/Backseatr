# Backseatr

Backseatr is a RuneLite plugin that adds a companion to Old School RuneScape. It captures snapshots of your game state (skills, inventory, equipment, nearby NPCs, location, recent events, etc), sends them to a local LLM, and shows the model's reply as a speech bubble next to an avatar. Each reply starts with a mood (neutral, angry, happy, smug or surprised), and the avatar's sprite changes to match.

## What it does

- Takes snapshots of the game state on a hotkey, on a rolling timer, or automatically when something notable happens (expensive loot, boss kill, death, pet, collection log item, level up, quest complete, optionally low HP).
- Saves every snapshot to disk as a screenshot plus a JSON dump of the game state, so the snapshots can be used as a dataset.
- Asks a local Ollama model for a one-line reply, with background facts pulled from a local OSRS Wiki retrieval server. (The AI responses are off by default; turn them on in the config panel)
- Shows the reply in a speech bubble and saves the full prompt and reply to disk for later analysis.

## What it doesn't do

- It is read-only. It never clicks, types or plays for you.
- Nothing leaves your machine. The model (Ollama) and the wiki server both run locally.

## Privacy note

Snapshots are saved locally and are not filtered of personal data. Depending on the config they include your character name, the names of nearby players, and recent chat (public, private and friends chat are all recorded by default; clan chat is off). The chat toggles in the config panel's "Chat capture" section control this.

## Requirements

- RuneLite (developer mode, to load the plugin; will change in future versions)
- Ollama, with the model named in the config panel installed
- Optional: the local RAG server (`rag_server.py`) on `127.0.0.1:8000`. If it isn't running, the plugin carries on without wiki context.

## Files

All RAG files (setup and server) are in the RAG directory with their own README from the Author's repo. My addition is the server and some minor fixes to make it work with my setup. (source repo: https://github.com/Ludwilton/OSRS-wiki-RAG)

All data and training scripts (and some result figures) are located in the data directory with their own README explaining the different functions. 

All Java files for the plugin itself are in `com.dilbodius.backseatr`.

| File | What it does |
|---|---|
| `BackseatrPlugin` | Entry point. Starts and stops everything, registers the event listeners and the two hotkeys (snapshot, rolling toggle), and connects the file-based banter source to the overlay. |
| `BackseatrConfig` | The config panel: banter file, bubble look, hotkeys, snapshot timing, auto-trigger toggles and thresholds, snapshot contents, chat capture, and all AI settings (model, endpoint, context mode, memory, temperature, two-pass RAG). |
| `SnapshotManager` | Runs captures. Handles the three triggers (manual, rolling, automatic), applies per-type cooldowns, creates one folder per capture, takes the screenshot, writes the files, and kicks off the AI request. |
| `AutoTriggerManager` | Watches RuneLite events (loot, chat messages, deaths, stat changes, game ticks) and asks `SnapshotManager` for a capture when something notable happens. |
| `RecentEventTracker` | Keeps a rolling buffer of recent events (chat, XP gains, loot, animations, hitsplats) so a snapshot includes what just happened, not only a still frame. |
| `GameStateCollector` | Builds the `state.json` content: player, skills, inventory, equipment, nearby NPCs/players/objects/ground items, activity flags and recent events. Must run on the client thread. |
| `ContextMode` | Turns the state into the text the model sees: `FULL` (all JSON), `TRIMMED` (no skills or meta, shorter lists) or `CUSTOM` (compact readable text). |
| `AiResponder` | Builds the prompt, runs the optional two-pass RAG lookup, calls Ollama on a background thread, parses the reply, keeps a short memory of past replies, and writes `response.json`. |
| `Emotion` | The five moods, their sprite files, and the parser for a leading `[TONE]` tag. |
| `BackseatrOverlay` | Draws the avatar, emotion label and speech bubble, and queues messages. It hides itself during screenshots so the bubble doesn't appear in the saved images. |
| `BanterSource` / `FileBanterSource` | A source of banter lines. `FileBanterSource` tails a text file and shows each new line, which is handy for testing the overlay without a model. |
| `rag_server.py` | (****Separate, not part of the plugin.) Local retrieval server over the OSRS Wiki. The plugin posts `{"query", "top_k"}` to `/retrieve` and expects `{"context", "sources"}` back. |


1. A snapshot is requested by a hotkey, the rolling timer, or `AutoTriggerManager`.
2. `SnapshotManager` creates a capture folder and, for each snapshot in the capture, has `GameStateCollector` read the game state on the client thread. The collector pulls recent events from `RecentEventTracker`.
3. For the first snapshot of a capture, if AI responses are enabled for that trigger type, `AiResponder` is given the reason for the snapshot and the state. Only one request runs at a time; a new one is skipped if the last hasn't finished.
4. `AiResponder` formats the state with `ContextMode`, optionally looks up wiki context, asks Ollama, and parses the reply. The comment (with its `[TONE]` tag) goes to `BackseatrOverlay`, where `Emotion` selects the sprite.
5. Meanwhile `SnapshotManager` hides the overlay for one frame, grabs the screenshot, and writes it with the state JSON.

## What gets saved

Each capture is one folder under the output directory:

```
<timestamp>_<reason>/
    metadata.json        trigger, reasons, snapshot count, blank label/notes
    snapshot_1.png       screenshot (bubble hidden)
    snapshot_1.json      full game state
    response.json        prompts, raw reply, parsed tone/summary/comment, latency, RAG terms and sources
```

Bursts add `snapshot_2` and so on. `response.json` is only written when the AI was asked, and includes blank `review` fields for hand grading.
