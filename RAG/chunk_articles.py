from dotenv import load_dotenv
import os
import json
import glob
import time
from uuid import uuid5, NAMESPACE_URL
from concurrent.futures import ProcessPoolExecutor, as_completed
from typing import List
from tqdm import tqdm
from langchain_chroma import Chroma
from langchain_ollama import OllamaEmbeddings
from langchain_text_splitters import RecursiveCharacterTextSplitter
import multiprocessing

load_dotenv()


def _require_env(name: str) -> str:
    val = os.getenv(name)
    if not val:
        raise RuntimeError(f"Missing required environment variable: {name}")
    return val


CHUNK_SIZE = 1000
CHUNK_OVERLAP = 150
if CHUNK_OVERLAP >= CHUNK_SIZE:
    CHUNK_OVERLAP = max(1, int(CHUNK_SIZE * 0.15))

text_splitter = RecursiveCharacterTextSplitter(
    chunk_size=CHUNK_SIZE,
    chunk_overlap=CHUNK_OVERLAP,
    length_function=len,
    is_separator_regex=False,
)


def load_articles(folder: str) -> List[dict]:
    articles = []
    for path in sorted(glob.glob(os.path.join(folder, "*.json"))):
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
        title = data.get("title", os.path.splitext(os.path.basename(path))[0])
        content = data.get("content", "").strip()
        raw_text = f"Title: {title}\n\n{content}" if content else f"Title: {title}"
        articles.append({
            "title": title,
            "raw_text": raw_text,
            "source": f"https://oldschool.runescape.wiki/w/{title.replace(' ', '_').replace('/', '_')}",
            "file_path": path,
            "article_id": str(uuid5(NAMESPACE_URL, title)),
        })
    return articles


def chunk_article(article: dict):
    docs = text_splitter.create_documents(
        [article["raw_text"]],
        metadatas=[{
            "source": article["source"],
            "title": article["title"],
            "file_path": article["file_path"],
            "article_length": len(article["raw_text"]),
            "parent_id": article["article_id"],
        }]
    )
    # Deterministic IDs so interrupted runs can safely resume without duplicates
    ids = [str(uuid5(NAMESPACE_URL, f"{article['title']}::{idx}")) for idx in range(len(docs))]
    return docs, ids


def embed_with_retry(embeddings: OllamaEmbeddings, texts: List[str], sub_batch: int = 32, retries: int = 4):
    vectors = []
    for start in range(0, len(texts), sub_batch):
        piece = texts[start:start + sub_batch]
        for attempt in range(retries):
            try:
                vectors.extend(embeddings.embed_documents(piece))
                break
            except Exception as e:
                if attempt == retries - 1:
                    raise
                wait = 2 * (attempt + 1)
                print(f"\nOllama embed hiccup ({e}); retrying in {wait}s...")
                time.sleep(wait)
    return vectors


def main():
    embedding_model = _require_env("EMBEDDING_MODEL")
    collection_name = _require_env("COLLECTION_NAME")
    database_location = _require_env("DATABASE_LOCATION")
    articles_dir = "clean_articles"
    max_workers = max(1, multiprocessing.cpu_count() - 1)
    batch_size = 256

    embeddings = OllamaEmbeddings(model=embedding_model)

    vector_store = Chroma(
        collection_name=collection_name,
        embedding_function=embeddings,
        persist_directory=database_location,
    )

    articles = load_articles(articles_dir)
    print(f"Loaded {len(articles)} articles")

    with ProcessPoolExecutor(max_workers=max_workers) as executor:
        futures = [executor.submit(chunk_article, a) for a in articles]

        with tqdm(total=len(articles), desc="Chunking", unit="article") as pbar:
            all_docs, all_ids = [], []
            for future in as_completed(futures):
                docs, ids = future.result()
                all_docs.extend(docs)
                all_ids.extend(ids)
                pbar.update(1)

    print(f"Ingesting {len(all_ids)} chunks...")
    for i in tqdm(range(0, len(all_docs), batch_size), desc="Embedding", unit="batch"):
        batch_docs = all_docs[i:i + batch_size]
        batch_ids = all_ids[i:i + batch_size]

        existing = set(vector_store.get(ids=batch_ids, include=[])["ids"])
        if len(existing) == len(batch_ids):
            continue

        todo_docs = [d for d, cid in zip(batch_docs, batch_ids) if cid not in existing]
        todo_ids = [cid for cid in batch_ids if cid not in existing]

        texts = [d.page_content for d in todo_docs]
        metadatas = [d.metadata for d in todo_docs]
        vectors = embed_with_retry(embeddings, texts, sub_batch=32)

        vector_store._collection.upsert(
            ids=todo_ids,
            embeddings=vectors,
            documents=texts,
            metadatas=metadatas,
        )

    print(f"Done — {len(all_ids)} chunks from {len(articles)} articles")


if __name__ == "__main__":
    multiprocessing.freeze_support()
    main()