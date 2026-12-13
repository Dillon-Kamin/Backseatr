# Backseatr data and training scripts

These Python scripts take snapshots collected by the plugin and turn them into a curated dataset, a fine-tuned model and an evaluation. Data not included.

## Pipeline at a glance

```
plugin snapshots
      |  curate_snapshots.py      pick the good ones          -> curated/sample_###/
      |  (split.json)             label each sample train or test (made by hand, see below)
      |  generate_candidates.py   teacher model writes 3 candidate comments per train sample
      |  check_candidates.py      sanity-check the candidates (text report and figures)
      |  rate_candidates.py       Train mode: pick and edit the best candidate
      |  export_training_data.py  write SFT / validation
      |  train_sft.py             QLoRA fine-tune, then merge the adapter
      |  (llama.cpp + Ollama)     convert to GGUF, quantize, load into Ollama (manual, see below)
      |  generate_candidates.py   run every test setup on the held-out test samples
      |  rate_candidates.py       Eval mode: blind rating of every setup's comments
      v  analyze_ratings.py       figures, tables and confidence intervals
```

## Requirements

- Ollama running locally (default `http://127.0.0.1:11434`) with the models you want to use
- The local RAG server running on `http://127.0.0.1:8000/retrieve` (only for setups that use retrieval)

## Data layout

Everything lives in one folder, `curated/` by default (made by using the curate_snapshots script on the snapshots in this directory):

```
curated/
    sample_001/ ...            snapshot_1.png, snapshot_1.json, metadata json (copied from the plugin's snapshots)
    curation_log.json          your include/skip decisions
    split.json                 {"sample_001": "train", ..., "sample_081": "test", ...}
    prompts/<id>.txt           each distinct system prompt used, named by hash
    upstream/                  cached wiki search terms and retrieved text, per sample
    candidates.jsonl           every generated comment 
    ratings.jsonl              every rating and pick
    export/                    sft_train.jsonl, sft_val.jsonl
    runs/sft_v1/               checkpoints, adapter/, merged/
```

`split.json` is not created by any script. Written myself with the cmd. This project used samples 1 to 80 for training and 81 to 110 for testing, split intentionally in contiguous blocks so near-duplicate snapshots don't leak across the split.

## The scripts

### `curate_snapshots.py`
Shows `snapshot_1.png` from each snapshot folder one at a time. 'Include' copies the metadata, `snapshot_1.json` and `snapshot_1.png` into `curated/sample_###`; skip leaves it out. The original folders are never changed. Decisions are saved after every key press, so you can quit and resume, and newly collected snapshots show up automatically.

Keys: `Y`/Enter include, `N`/Space skip, `B`/Left undo, `Q`/Esc quit.

```
python curate_snapshots.py --src "C:\Users\you\.runelite\backseatr\snapshots" --dst curated
```

### `generate_candidates.py`
Writes candidate comments for the samples in `curated/` using a model. It rebuilds the same prompt the plugin builds (the context formatting from `ContextMode`, the wiki-term extraction, per-term retrieval, and the reply parser), so offline results match live play. The one difference is that the "recent replies" memory is left empty.

For each sample it:
1. Formats the snapshot into context text (`--context-mode`, default `CUSTOM`).
2. Runs the upstream step once: a model extracts wiki search terms, and each term is looked up separately on the RAG server. The result is cached in `upstream/`, so every later run with another model sees identical retrieved text. Use the same `--extract-model` each time.
3. Samples `--n` replies in the `[TONE] (description) comment` format.
4. Appends one line per candidate to `candidates.jsonl`. Reruns skip candidates that already exist, so it is safe to stop and resume.

Useful flags:

| Flag | Meaning |
|---|---|
| `--model` | Model that writes the final comments (required) |
| `--extract-model` | Model for the RAG query step |
| `--split train\|test\|all` | Which samples to run. Defaults to `train` when `split.json` exists |
| `--no-rag` | Skip retrieval |
| `--no-think` | Send `think=false` to reasoning models |
| `--system-prompt-file` | Prompt to use instead of the built-in default |
| `--setup-name` | Label stored on each candidate; this is what the analysis groups by |
| `--n`, `--temperature`, `--seed` | Candidates per sample, sampling temperature, base seed |
| `--retrieval per-term\|single`, `--max-terms`, `--per-term-k` | Retrieval style and size |
| `--upstream-only` | Fill the retrieval cache without writing candidates |
| `--refresh-upstream` | Ignore the cache |
| `--limit`, `--samples` | Quick tests on a few samples |

```
# teacher candidates for training data
python generate_candidates.py --model qwen3:14b --no-think --n 3 --system-prompt-file system_prompt.txt
```

### `check_candidates.py`
Summarizes `candidates.jsonl` per setup: share of replies in the right format, tone mix, comment length against the 140-character bubble limit, how similar the candidates for one snapshot are, how many comments have a unique opening, prompt size against the context window, and median latency. It warns about near-duplicate candidates, prompts close to the context limit and empty retrieval.

```
python check_candidates.py --figs figs --split test
```

`--figs <dir>` also writes one PNG per panel plus `overview.png`. `--no-text` skips the text report.

### `rate_candidates.py`
A Streamlit app for rating. It writes to `ratings.jsonl`. Mode is chosen in the sidebar, and each mode only shows its own split.

```
streamlit run rate_candidates.py -- --curated curated
```

- **Train: pick & edit** (train samples). Pick the best candidate, optionally edit it into a final "gold standard" line, and tag problems on any candidate. Gold lines become the SFT data; tagged candidates become rejected examples for DPO (not implemented in the current version, only finetuning).
- **Eval: full rubric** (test samples). Every setup's comment for a sample is shown shuffled with the setup hidden. Type one code per comment, for example `4534 h`: four digits from 1 to 5 for context, accuracy, tone and humor, then optional letters. `h` means the comment states something false; `d` means the description in parentheses doesn't match the screenshot. Then judge once per sample whether the retrieved wiki text was relevant. Format is not rated by hand because parse rate and length are measured automatically.

### `export_training_data.py`
Turns Train-mode picks into fine-tuning files in `curated/export/`. Only train-split samples are used. Each example holds the exact system and user messages the model saw (including the retrieved wiki text) and your edited gold line as the completion. Validation examples are held out in whole blocks (default: every 8th block of 4 samples) so neighbouring snapshots don't leak into training.

```
python export_training_data.py --curated curated
```

It prints how many examples were exported, how many winners you edited, approximate prompt length and the problem tags it found.

### `train_sft.py`
QLoRA fine-tune of `Qwen/Qwen3-4B-Instruct-2507` (4-bit base, LoRA on all attention and MLP projections). Loss is computed on the completion line only. It refuses to start if any example is longer than `--max-length`, because truncation would cut off the answer. Checkpoints are saved every `--save-steps` and training resumes automatically from the newest one. (Checkpoints are useful especially if the loss suddenly starts going up instead of plateauing) 

```
python train_sft.py train --data curated/export --out runs/sft_v1 --max-length 5120
python train_sft.py merge --out runs/sft_v1
```

Defaults: rank 16, learning rate 1e-4, 3 epochs, batch size 1 with gradient accumulation 8. Prompts here are long (wiki text plus game state), so `--max-length` has to exceed the longest example; this project needed 5120 (but would need to be edited if longer game context or wiki chunks were grabbed. ~5000 was fine in this case because the model had a limit of 8192). `merge` writes full weights to `runs/sft_v1/merged`.

**After merging:** convert `merged/` to GGUF with llama.cpp's `convert_hf_to_gguf.py`, quantize with `llama-quantize` (Q4_K_M, about 2.5 GB), and add it to Ollama with a Modelfile (named it `backseatr-sft`, in this case).

### `analyze_ratings.py`
Reads the Eval ratings and produces the results: a text report, `results_summary.csv` and figures (`scores_by_setup`, `error_rates`, `paired_differences`, `score_distributions`, `retrieval_relevance`, `tone_vs_humor`).

How the statistics work:
- The unit of analysis is the snapshot. Each setup's comments for one snapshot are averaged first, so every snapshot counts equally.
- 95% intervals come from a bootstrap that resamples snapshots with replacement.
- Comparisons between setups are paired (the difference is computed per snapshot, then bootstrapped). A difference counts as clear only when its interval excludes zero (can say for certain that there is a difference, could not be random chance).

```
python analyze_ratings.py --curated curated --out figs_ratings
python analyze_ratings.py --contrasts "2-1,3-2,6-3,5-2,6-5,6-4"
```

Setups whose names start with a number can be referred to by that number in `--contrasts`; `a-b` means setup a minus setup b. The default contrasts expect the six setups below.

## System prompt files

- `system_prompt_old.txt`: the original, minimal prompt.
- `system_prompt.txt`: the refined prompt, with stricter style rules and few-shot examples.

Both are passed to `generate_candidates.py` with `--system-prompt-file`. Each distinct prompt is also saved under `curated/prompts/<hash>.txt`, and the export script reads the prompt a candidate was generated with from there, so training matches what the model saw.

## The six test setups

All are run with `--split test --n 2`. The wiki-term step always uses the base 4B model (`--extract-model`) so retrieval is identical across setups.

| # | Setup name | Model | Prompt | Retrieval |
|---|---|---|---|---|
| 1 | `1_base_origprompt_norag` | base Qwen3-4B-Instruct | old | no |
| 2 | `2_base_refined_norag` | base | refined | no |
| 3 | `3_base_refined_rag` | base | refined | yes |
| 4 | `4_teacher_refined_rag` | `qwen3:14b` (`--no-think`) | refined | yes |
| 5 | `5_finetuned_refined_norag` | `backseatr-sft` | refined | no |
| 6 | `6_finetuned_refined_rag` | `backseatr-sft` | refined | yes |

Example for setup 6:

```
python generate_candidates.py --model backseatr-sft --extract-model <base 4B tag> \
    --split test --n 2 --system-prompt-file system_prompt.txt \
    --setup-name 6_finetuned_refined_rag
```
