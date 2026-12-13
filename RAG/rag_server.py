import os
from dotenv import load_dotenv
from fastapi import FastAPI
from pydantic import BaseModel
from langchain_chroma import Chroma
from langchain_ollama import OllamaEmbeddings

load_dotenv()

app = FastAPI(title="OSRS Wiki RAG Retriever")

embeddings = OllamaEmbeddings(model=os.getenv("EMBEDDING_MODEL", "qwen3-embedding:0.6b"))
vector_store = Chroma(
    collection_name=os.getenv("COLLECTION_NAME", "rag_data"),
    embedding_function=embeddings,
    persist_directory=os.getenv("DATABASE_LOCATION", "chroma_db"),
)

# Skip FlashRank here for low latency (~30-50ms) inside a live game loop
retriever = vector_store.as_retriever(
    search_type="similarity",
    search_kwargs={"k": 3},
)


class RetrieveRequest(BaseModel):
    query: str
    top_k: int = 3


class RetrieveResponse(BaseModel):
    context: str
    sources: list[str]


@app.get("/health")
def health():
    return {"status": "ok"}


@app.post("/retrieve", response_model=RetrieveResponse)
def retrieve(req: RetrieveRequest):
    formatted_query = (
        "Instruct: Retrieve Old School RuneScape wiki facts relevant to the player's current activity\n"
        f"Query: {req.query}"
    )
    docs = vector_store.similarity_search(formatted_query, k=req.top_k)

    chunks = []
    sources = []
    for doc in docs:
        title = doc.metadata.get("title", "Unknown")
        sources.append(title)
        chunks.append(f"[{title}]\n{doc.page_content.strip()}")

    return RetrieveResponse(
        context="\n\n---\n\n".join(chunks),
        sources=sources,
    )