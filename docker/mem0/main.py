import os
import logging
from typing import List, Optional, Dict, Any
from fastapi import FastAPI, HTTPException, Query
from pydantic import BaseModel

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger("mem0-service")

app = FastAPI(title="Mem0 Universal Memory Service", version="2.0.0")

# 从环境变量读取配置
PG_HOST = os.getenv("PG_HOST", "postgres")
PG_PORT = int(os.getenv("PG_PORT", "5432"))
PG_USER = os.getenv("PG_USER", "postgres")
PG_PASSWORD = os.getenv("PG_PASSWORD", "123456")
PG_DATABASE = os.getenv("PG_DATABASE", "ai_chat")
COLLECTION_NAME = os.getenv("MEM0_COLLECTION_NAME", "mem0_memories")

OPENAI_API_KEY = os.getenv("OPENAI_API_KEY", "").strip()
# mem0ai 2.x 推荐 OPENAI_BASE_URL，同时兼容旧环境变量 OPENAI_API_BASE
OPENAI_BASE_URL = (
    os.getenv("OPENAI_BASE_URL")
    or os.getenv("OPENAI_API_BASE")
    or "https://dashscope.aliyuncs.com/compatible-mode/v1"
).strip()
LLM_MODEL = os.getenv("LLM_MODEL", "qwen-turbo").strip()
EMBEDDING_MODEL = os.getenv("EMBEDDING_MODEL", "text-embedding-v3").strip()
# DashScope text-embedding-v3 默认输出 1024 维；如换 1536 维模型可通过 EMBEDDING_DIMS 覆盖
EMBEDDING_DIMS = int(os.getenv("EMBEDDING_DIMS", "1024"))

# 默认关闭静默内存降级：持久化失败返回 503，由 Java 侧 Mem0Client 做显式告警的 Fail-Open 降级；
# 仅在本地无数据库纯演示时可显式开启 MEM0_ALLOW_MEMORY_FALLBACK=true
ALLOW_MEMORY_FALLBACK = os.getenv("MEM0_ALLOW_MEMORY_FALLBACK", "false").lower() in ("1", "true", "yes")

memory_client = None
last_init_error: Optional[str] = None

# 仅在显式开启 ALLOW_MEMORY_FALLBACK 时启用的进程内存兜底
fallback_store: Dict[str, List[Dict[str, Any]]] = {}


def has_valid_api_key() -> bool:
    return bool(OPENAI_API_KEY) and OPENAI_API_KEY != "sk-dummy-key"


def build_mem0_config() -> Dict[str, Any]:
    return {
        "vector_store": {
            "provider": "pgvector",
            "config": {
                "host": PG_HOST,
                "port": PG_PORT,
                "user": PG_USER,
                "password": PG_PASSWORD,
                "dbname": PG_DATABASE,
                "collection_name": COLLECTION_NAME,
                "embedding_model_dims": EMBEDDING_DIMS,
            },
        },
        "llm": {
            "provider": "openai",
            "config": {
                "model": LLM_MODEL,
                "api_key": OPENAI_API_KEY if has_valid_api_key() else "sk-dummy-key",
                "openai_base_url": OPENAI_BASE_URL,
            },
        },
        "embedder": {
            "provider": "openai",
            "config": {
                "model": EMBEDDING_MODEL,
                "embedding_dims": EMBEDDING_DIMS,
                "api_key": OPENAI_API_KEY if has_valid_api_key() else "sk-dummy-key",
                "openai_base_url": OPENAI_BASE_URL,
            },
        },
    }


def get_memory_client():
    global memory_client, last_init_error
    if memory_client is None:
        try:
            from mem0 import Memory

            config = build_mem0_config()
            memory_client = Memory.from_config(config)
            last_init_error = None
            logger.info(
                "Mem0 Memory client initialized with pgvector (collection=%s, embedding=%s, dims=%d, api_key_configured=%s).",
                COLLECTION_NAME,
                EMBEDDING_MODEL,
                EMBEDDING_DIMS,
                has_valid_api_key(),
            )
        except Exception as e:
            last_init_error = str(e)
            logger.error("Failed to initialize Mem0 client: %s", e)
            memory_client = None
    return memory_client


def _extract_items(raw: Any) -> List[Any]:
    """兼容 mem0ai 2.x 的 {'results': [...]} 字典返回和旧版列表返回。"""
    if isinstance(raw, dict):
        items = raw.get("results", [])
        return items if isinstance(items, list) else []
    if isinstance(raw, list):
        return raw
    return []


def _extract_memory_texts(raw: Any) -> List[str]:
    formatted: List[str] = []
    for item in _extract_items(raw):
        if isinstance(item, dict):
            text = item.get("memory") or item.get("text")
            if text:
                formatted.append(str(text))
        else:
            text = getattr(item, "memory", None)
            if text:
                formatted.append(str(text))
    return formatted


class MessageItem(BaseModel):
    role: str = "user"
    content: str


class AddMemoryRequest(BaseModel):
    messages: Optional[List[MessageItem]] = None
    text: Optional[str] = None
    user_id: str
    metadata: Optional[Dict[str, Any]] = None


class SearchMemoryRequest(BaseModel):
    query: str
    user_id: str
    limit: Optional[int] = 5
    threshold: Optional[float] = None


@app.get("/health")
def health():
    client = get_memory_client()
    api_key_ready = has_valid_api_key()
    if client is not None and api_key_ready:
        status = "ok"
        backend = "pgvector"
    elif client is not None and not api_key_ready:
        status = "degraded"
        backend = "pgvector_missing_api_key"
    elif ALLOW_MEMORY_FALLBACK:
        status = "degraded"
        backend = "memory_fallback"
    else:
        status = "unavailable"
        backend = "unavailable"

    return {
        "status": status,
        "service": "mem0-service",
        "backend": backend,
        "collection_name": COLLECTION_NAME,
        "llm_model": LLM_MODEL,
        "embedding_model": EMBEDDING_MODEL,
        "embedding_dims": EMBEDDING_DIMS,
        "api_key_configured": api_key_ready,
        "allow_memory_fallback": ALLOW_MEMORY_FALLBACK,
        "last_error": last_init_error,
    }


@app.post("/v1/memories/")
def add_memory(req: AddMemoryRequest):
    content = req.text
    if not content and req.messages:
        content = "\n".join([f"{m.role}: {m.content}" for m in req.messages])

    if not content or not content.strip():
        raise HTTPException(status_code=400, detail="Either 'text' or 'messages' must be provided")

    client = get_memory_client()
    if client is not None:
        try:
            # mem0ai 2.x add() 仍支持顶层 user_id 参数
            result = client.add(content, user_id=req.user_id, metadata=req.metadata or {})
            logger.info("Added memory for user %s: %s", req.user_id, result)
            return {"status": "success", "backend": "pgvector", "result": result}
        except Exception as e:
            logger.error("Mem0 add failed for user %s: %s", req.user_id, e)
            if not ALLOW_MEMORY_FALLBACK:
                raise HTTPException(status_code=503, detail=f"Mem0 persistent add failed: {e}")

    if not ALLOW_MEMORY_FALLBACK:
        raise HTTPException(
            status_code=503,
            detail=f"Mem0 client unavailable: {last_init_error or 'initialization failed'}",
        )

    # 仅在显式开启 ALLOW_MEMORY_FALLBACK 时退回内存存储
    user_list = fallback_store.setdefault(req.user_id, [])
    user_list.append(
        {
            "id": f"mem_{len(user_list) + 1}",
            "memory": content,
            "user_id": req.user_id,
        }
    )
    return {"status": "success", "backend": "memory_fallback", "memory": content}


@app.post("/v1/memories/search/")
def search_memory(req: SearchMemoryRequest):
    top_k = max(1, req.limit or 5)
    client = get_memory_client()
    if client is not None:
        try:
            # mem0ai 2.x 移除了 search() 顶层 user_id 参数，必须通过 filters 传递，且数量参数为 top_k
            search_kwargs: Dict[str, Any] = {
                "filters": {"user_id": req.user_id},
                "top_k": top_k,
            }
            if req.threshold is not None:
                search_kwargs["threshold"] = req.threshold

            raw = client.search(req.query, **search_kwargs)
            formatted = _extract_memory_texts(raw)[:top_k]
            logger.info("Search memory for user %s, results count: %d", req.user_id, len(formatted))
            return formatted
        except Exception as e:
            logger.error("Mem0 search failed for user %s: %s", req.user_id, e)
            if not ALLOW_MEMORY_FALLBACK:
                raise HTTPException(status_code=503, detail=f"Mem0 persistent search failed: {e}")

    if not ALLOW_MEMORY_FALLBACK:
        raise HTTPException(
            status_code=503,
            detail=f"Mem0 client unavailable: {last_init_error or 'initialization failed'}",
        )

    user_mems = fallback_store.get(req.user_id, [])
    matched = [m["memory"] for m in user_mems if any(w in m["memory"] for w in req.query.split())]
    if not matched and user_mems:
        matched = [m["memory"] for m in user_mems[:top_k]]
    return matched[:top_k]


@app.get("/v1/memories/{user_id}")
def get_all_memories(user_id: str, limit: int = Query(default=20, ge=1, le=200)):
    client = get_memory_client()
    if client is not None:
        try:
            # mem0ai 2.x get_all() 必须通过 filters 传递 user_id，且返回 {'results': [...]}
            raw = client.get_all(filters={"user_id": user_id}, top_k=limit)
            return _extract_items(raw)
        except Exception as e:
            logger.error("Mem0 get_all failed for user %s: %s", user_id, e)
            if not ALLOW_MEMORY_FALLBACK:
                raise HTTPException(status_code=503, detail=f"Mem0 persistent get_all failed: {e}")

    if not ALLOW_MEMORY_FALLBACK:
        raise HTTPException(
            status_code=503,
            detail=f"Mem0 client unavailable: {last_init_error or 'initialization failed'}",
        )

    return fallback_store.get(user_id, [])[:limit]


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host="0.0.0.0", port=8888)
