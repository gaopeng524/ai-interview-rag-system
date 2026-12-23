"""
Mem0 sidecar 合约与接口回归测试（针对 mem0ai==2.2.1）：
1. 验证 build_mem0_config() 通过真实 mem0.configs.base.MemoryConfig 校验且维度默认 1024；
2. 验证 /v1/memories/search/ 与 /v1/memories/{user_id} 按 mem0ai 2.x 要求使用 filters={'user_id': ...}
   和 top_k 参数，能通过真实 Memory._reject_top_level_entity_params 校验并正确解包 {'results': [...]}；
3. 验证默认关闭静默内存降级：持久层异常时返回 HTTP 503（由 Java 侧做显式告警的 Fail-Open），
   且 /health 诚实暴露后端状态。
"""

import inspect
import sys
import unittest
from pathlib import Path
from unittest.mock import MagicMock, patch

from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parent))
import main as mem0_app  # noqa: E402


class Mem0SidecarContractTest(unittest.TestCase):
    def setUp(self):
        mem0_app.memory_client = None
        mem0_app.last_init_error = None
        mem0_app.fallback_store.clear()
        mem0_app.ALLOW_MEMORY_FALLBACK = False
        self.client = TestClient(mem0_app.app)

    def test_config_validates_with_real_mem0_v2_and_uses_1024_dims(self):
        from mem0.configs.base import MemoryConfig

        cfg = mem0_app.build_mem0_config()
        self.assertEqual(cfg["vector_store"]["config"]["embedding_model_dims"], 1024)
        self.assertEqual(cfg["embedder"]["config"]["embedding_dims"], 1024)
        self.assertEqual(cfg["embedder"]["config"]["model"], "text-embedding-v3")

        parsed = MemoryConfig(**cfg)
        self.assertEqual(parsed.vector_store.provider, "pgvector")
        self.assertEqual(parsed.vector_store.config.embedding_model_dims, 1024)
        self.assertEqual(parsed.embedder.config["embedding_dims"], 1024)

    def test_search_and_get_all_match_real_mem0_v2_signatures_and_unwrap_results(self):
        from mem0.memory.main import Memory, _reject_top_level_entity_params

        search_sig = inspect.signature(Memory.search)
        get_all_sig = inspect.signature(Memory.get_all)
        add_sig = inspect.signature(Memory.add)

        fake_mem = MagicMock()

        def fake_add(messages, *, user_id=None, metadata=None, **kwargs):
            add_sig.bind(fake_mem, messages, user_id=user_id, metadata=metadata, **kwargs)
            return {"results": [{"id": "m1", "memory": "擅长 Java 并发", "event": "ADD"}]}

        def fake_search(query, *, top_k=20, filters=None, threshold=0.1, **kwargs):
            _reject_top_level_entity_params(kwargs, "search")
            search_sig.bind(fake_mem, query, top_k=top_k, filters=filters, threshold=threshold, **kwargs)
            self.assertEqual(filters, {"user_id": "user_42"})
            self.assertEqual(top_k, 3)
            return {
                "results": [
                    {"id": "m1", "memory": "熟悉 Redis 分布式锁", "score": 0.91},
                    {"id": "m2", "memory": "对 RocketMQ 2PC 事务消息有实战经验", "score": 0.87},
                ]
            }

        def fake_get_all(*, filters=None, top_k=20, **kwargs):
            _reject_top_level_entity_params(kwargs, "get_all")
            get_all_sig.bind(fake_mem, filters=filters, top_k=top_k, **kwargs)
            self.assertEqual(filters, {"user_id": "user_42"})
            return {"results": [{"id": "m1", "memory": "熟悉 Redis 分布式锁"}]}

        fake_mem.add.side_effect = fake_add
        fake_mem.search.side_effect = fake_search
        fake_mem.get_all.side_effect = fake_get_all
        mem0_app.memory_client = fake_mem

        r_add = self.client.post("/v1/memories/", json={"text": "候选人熟悉 Redis 锁", "user_id": "user_42"})
        self.assertEqual(r_add.status_code, 200)
        self.assertEqual(r_add.json()["backend"], "pgvector")

        r_search = self.client.post(
            "/v1/memories/search/",
            json={"query": "Redis", "user_id": "user_42", "limit": 3},
        )
        self.assertEqual(r_search.status_code, 200)
        self.assertEqual(
            r_search.json(),
            ["熟悉 Redis 分布式锁", "对 RocketMQ 2PC 事务消息有实战经验"],
        )

        r_all = self.client.get("/v1/memories/user_42?limit=10")
        self.assertEqual(r_all.status_code, 200)
        self.assertEqual(r_all.json(), [{"id": "m1", "memory": "熟悉 Redis 分布式锁"}])

    def test_persistent_failure_returns_503_instead_of_silent_memory_fallback(self):
        fake_mem = MagicMock()
        fake_mem.search.side_effect = RuntimeError("dimension mismatch")
        mem0_app.memory_client = fake_mem

        r = self.client.post("/v1/memories/search/", json={"query": "Java", "user_id": "user_1", "limit": 3})
        self.assertEqual(r.status_code, 503)
        self.assertIn("dimension mismatch", r.json()["detail"])

    def test_health_exposes_real_backend_and_dims(self):
        with patch.object(mem0_app, "get_memory_client", return_value=None):
            mem0_app.last_init_error = "connection refused"
            r = self.client.get("/health")
            self.assertEqual(r.status_code, 200)
            body = r.json()
            self.assertEqual(body["status"], "unavailable")
            self.assertEqual(body["backend"], "unavailable")
            self.assertEqual(body["embedding_dims"], 1024)
            self.assertEqual(body["last_error"], "connection refused")


if __name__ == "__main__":
    unittest.main()
