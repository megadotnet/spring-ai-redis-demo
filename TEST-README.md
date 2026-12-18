# 测试指南

## 测试类型

本项目包含以下类型的测试：

1. **单元测试（模拟测试）**：不依赖 Docker 环境，使用 Mockito 等模拟对象进行测试，类名一般为 `*Test`（如 `RagDataLoaderTest`、`BM25SearchServiceTest`、`BM25DocumentPersistenceServiceTest`、`HybridSearchServiceTest`、`RagServiceTest`、`RagControllerTest` 等）。
2. **BM25 索引重建集成测试**：`Bm25IndexRecoveryIntegrationTest`，类名以 `IntegrationTest` 结尾，但使用真实 Lucene 内存索引、仅 mock 外部 I/O，**不依赖 Docker**。
3. **TestContainers 集成测试**：`RagDataLoaderIntegrationTest`，声明了 `@Testcontainers` 与静态 Milvus 容器（`milvusdb/milvus:v2.6.7`），**启用后需要 Docker 环境**；但当前其 3 个测试方法均未标注 `@Test`（其中 2 个还标注了 `@Disabled`），因此实际执行时不会启动容器。
4. **评估测试**：`RagEvaluationTest`、`FaithfulnessEvaluationTest`、`CorrectnessEvaluationTest`，使用 `@SpringBootTest` 与 `application-evaluation.properties`，仅当环境变量 `SILICONFLOW_KEY` 非空时才执行，未设置时由 JUnit 自动跳过。

> Maven Surefire 在 `pom.xml` 中配置的包含规则为 `**/*Test.java`，因此 `Bm25IndexRecoveryIntegrationTest` 与 `RagDataLoaderIntegrationTest` 也会被 `mvn test` 执行。`maven-failsafe-plugin` 同时配置了 `**/*IT.java` 与 `**/*IntegrationTest.java`（绑定 `integration-test`/`verify` 阶段），执行 `mvn verify` 时这两类 `IntegrationTest` 会再执行一遍。

## 如何运行测试

### 运行所有测试

```bash
mvn test
```

> 注意：`RagDataLoaderIntegrationTest` 当前没有可执行的 `@Test` 方法，不会实际启动 Milvus 容器；若启用其中的测试方法则需可用的 Docker 环境。未设置 `SILICONFLOW_KEY` 时三个评估测试会自动跳过。

### 仅运行不依赖 Docker 的测试（排除 TestContainers 集成测试）

```bash
mvn test -Dtest="!RagDataLoaderIntegrationTest"
```

- Surefire 支持 `!` 排除语法；被排除的是声明了 TestContainers 容器的 `RagDataLoaderIntegrationTest`，`Bm25IndexRecoveryIntegrationTest` 仍会执行。
- 评估测试未设置 `SILICONFLOW_KEY` 时自动跳过。

### 仅运行 `*IntegrationTest`

```bash
mvn test -Dtest=*IntegrationTest
```

会匹配到 `RagDataLoaderIntegrationTest`（当前无 `@Test` 方法，启用后需 Docker）和 `Bm25IndexRecoveryIntegrationTest`（不需要 Docker）。

## 测试配置

- `src/test/resources/application-test.yml`：仅由 `RagDataLoaderIntegrationTest` 通过 `@ActiveProfiles("test")` 激活，不是全局测试配置。
- `src/test/resources/application-evaluation.properties`：由三个评估测试通过 `@TestPropertySource` 加载。
- `src/test/resources/testcontainers.properties`：Testcontainers 的 Docker 主机配置。

## BM25 索引运维修复与验证

混合检索（`hybrid.search.enabled=true`）下，BM25 全文索引基于内存 Lucene（`ByteBuffersDirectory`），并通过 Redis 持久化
（Redis Key：`bm25:doc:<docId>` 存储文档文本、`bm25:index:docs` 为文档 ID 集合）。
当出现「Redis 曾连接失败、现已恢复，且 Milvus 中已有数据」时，启动流程不会自动补建 BM25 索引：
`BM25SearchService` Bean 创建时会调用 `restoreFromPersistence()` 从 Redis 恢复，Redis 无持久化数据时返回 `false`；
随后 `RagDataLoader.run()` 在 `checkDbCollectionRecords()` 发现 Milvus 已有文档数达到阈值 `MIN_EXISTING_DOCUMENTS = 10`
时会记录 `Embeddings already loaded (found N documents). Skipping` 并提前返回，不会重新构建 BM25。
此时用以下两个运维接口处理。

### 接口一：状态自检 `GET /admin/bm25/status`

返回内存 / Redis / Milvus 三处计数与健康判定，用于定位「BM25 静默退化为纯向量」：

```bash
curl http://localhost:8080/admin/bm25/status
```

响应示例：

```json
{
  "hybridEnabled": true,
  "indexBuilt": false,
  "memCount": 0,
  "redisConfigured": true,
  "redisAvailable": true,
  "redisCount": 0,
  "milvusCount": 128,
  "healthy": false,
  "consistentWithMilvus": false,
  "recommendation": "BM25 index missing while Milvus has data; call POST /admin/bm25/rebuild"
}
```

字段含义：

| 字段 | 说明 |
| --- | --- |
| `hybridEnabled` | `BM25SearchService` Bean 是否存在，该 Bean 受 `@ConditionalOnProperty(hybrid.search.enabled=true)` 控制，等价于混合检索是否启用 |
| `indexBuilt` / `memCount` | 当前进程内存 BM25 索引是否已建、文档数 |
| `redisConfigured` | `BM25DocumentPersistenceService` Bean 是否存在（`hybrid.search.enabled=true` 且存在 `StringRedisTemplate` 时创建） |
| `redisAvailable` / `redisCount` | Redis 持久化是否可用（OOM 后会被置为不可用）、Redis `bm25:index:docs` 集合中的文档数 |
| `milvusCount` | Milvus collection 文档数（查询失败时为 -1） |
| `healthy` | `indexBuilt` 且 `memCount > 0` |
| `consistentWithMilvus` | `healthy && milvusCount > 0 && |memCount - milvusCount| <= max(1, milvusCount / 20)`（约 ±5%，且 Milvus 计数为 0 或查询失败时为 `false`） |
| `recommendation` | 下一步动作建议：混合检索未启用时返回 `"hybrid.search.enabled=false, BM25 disabled"`；索引不健康且 `milvusCount > 0` 时返回 `"BM25 index missing while Milvus has data; call POST /admin/bm25/rebuild"`；索引不健康且 `milvusCount <= 0` 时返回 `"no data loaded yet"`；计数不一致时返回 `"BM25 count (X) diverges from Milvus (Y); consider POST /admin/bm25/rebuild"`；正常时返回 `"OK"` |

### 接口二：索引重建 `POST /admin/bm25/rebuild`

全量清空内存索引与 Redis 持久化后，从**原始数据源**重建 BM25 索引并重新持久化。
仅读取文本、不做 embedding、不写 Milvus，因此不会重复消耗向量资源或产生重复索引：

```bash
curl -X POST http://localhost:8080/admin/bm25/rebuild
```

成功响应示例（HTTP 200，`error` 字段为 `null`）：

```json
{ "success": true, "bm25DocumentCount": 128, "message": "BM25 index rebuilt", "error": null }
```

从数据源未解析出任何文档时，仍返回 HTTP 200，但 `bm25DocumentCount` 为 `0`、`message` 为 `"No documents loaded from data source"`。

失败响应示例（HTTP 500，例如混合检索未启用或读取数据源失败）：

```json
{ "success": false, "bm25DocumentCount": null, "message": null, "error": "Hybrid search is disabled (hybrid.search.enabled=false); cannot rebuild BM25 index" }
```

> 注意：rebuild 默认读取 `classpath:/data/beers.json.gz`；若该资源不存在，会通过 `FileDownloader` 从
> `RagDataLoader.DATA_BEERS_JSON_GZ`（`https://arxiv.org/pdf/2506.10380`）下载临时 PDF 文件再解析。
> 请确保 `chunking.*` 配置与最初写入 Milvus 时一致，否则 docId 漂移会影响 RRF 融合质量。

### 三种故障场景验证步骤

#### 场景一：正常恢复（Redis 中已有完整 BM25 数据）

1. 在 Redis 含完整 BM25 数据的情况下重启应用。
2. 观察日志：在创建 `BM25SearchService` Bean 时会恢复索引，应出现 `Restored BM25 index from Redis with N documents`。
3. 调 `GET /admin/bm25/status`：预期 `indexBuilt=true`、`redisCount≈memCount≈milvusCount`、`healthy=true`、`consistentWithMilvus=true`（需 `milvusCount > 0` 且偏差在阈值内）、`recommendation="OK"`。
4. 此场景**无需**调用 rebuild。

#### 场景二：Redis 无历史 BM25 数据（Milvus 也为空）

1. 清空 Redis 的 BM25 key：`redis-cli --scan --pattern 'bm25:*' | xargs redis-cli del`（同时清除 `bm25:doc:*` 与 `bm25:index:docs`）。
2. 在 Milvus collection 文档数少于 10 时启动应用，`RagDataLoader.run()` 会加载数据并构建 BM25。
3. 观察日志：`Building BM25 index for hybrid search...` 与 `BM25 index built successfully with N documents`。
4. 调 `GET /admin/bm25/status`：预期 `indexBuilt=true`、三处计数一致、`healthy=true`、`consistentWithMilvus=true`、`recommendation="OK"`。

#### 场景三：Milvus 已有数据但 BM25 索引缺失（本运维重点场景）

1. 保持 Milvus 有数据，清空 Redis 的 BM25 key（同场景二第 1 步）。
2. 重启应用：日志会出现 `No persisted documents found in Redis`，以及 `Embeddings already loaded (found N documents). Skipping`；此时发起一次混合检索（如调用 `/chat/{chatId}` 或 `/api/agent/chat`）会打印 `BM25 index not built, skipping BM25 search` —— 这正是「启动不会自动补建」的根因。
3. 调 `GET /admin/bm25/status`：预期 `indexBuilt=false`、`memCount=0`、`milvusCount>0`、`healthy=false`、`recommendation` 提示需要 rebuild。
4. 调 `POST /admin/bm25/rebuild`：观察日志 `Manual BM25 index rebuild requested. Clearing existing BM25 index and Redis persistence...` 与 `BM25 index rebuilt with N documents (source M docs)`。
5. 再次调 `GET /admin/bm25/status`：预期 `healthy=true`、`consistentWithMilvus=true`、`recommendation="OK"`（前提是 `milvusCount > 0` 且内存计数与 Milvus 偏差在阈值内）。
6. 验证 BM25 已真正参与召回：发起一次混合检索（原生通道 `POST /chat/{chatId}` 或 Agent 通道 `POST /api/agent/chat`），确认日志出现 `Using hybrid search (BM25 + vector) mode` 与 `Hybrid search completed. Vector: X, BM25: Y, Fused: Z`，且 `BM25` 结果数大于 0。
   > 注意：`POST /retrieve`（`RagService.retrieveForTesting`）固定直接调用 `VectorStore.similaritySearch`，是纯向量检索，**不经过** `HybridSearchService`/BM25，其返回的 `metadata` 为 Milvus 文档原始 metadata，不会包含混合检索写入的 `sources` 字段，因此不能用 `/retrieve` 验证 BM25 参与召回。

### 相关自动化测试

- `Bm25IndexRecoveryIntegrationTest`：串联真实 `RagDataLoader` + `HybridSearchService` + `BM25SearchService`（真实 Lucene），覆盖 rebuild 可用性、幂等性、空数据源、混合禁用与委托状态查询，**不依赖 Docker**。
- `RagControllerTest`：通过 `@WebMvcTest` + MockMvc 覆盖 `/admin/bm25/status` 与 `/admin/bm25/rebuild` 的 HTTP 契约（成功 200、失败 500），并覆盖 `/retrieve`、`/chat/startChat`、`/chat/history/{chatId}`。

```bash
mvn test -Dtest=Bm25IndexRecoveryIntegrationTest,RagControllerTest
```

## 常见问题

### 集成测试失败，提示"Could not find a valid Docker environment"

这通常由启用后的 `RagDataLoaderIntegrationTest`（`@Testcontainers`，使用 TestContainers 启动 Milvus 容器）触发，表明 TestContainers 无法找到有效的 Docker 环境。`Bm25IndexRecoveryIntegrationTest` 不依赖 Docker。请参考 `DOCKER-README.md` 文件了解如何解决此问题。当前 `RagDataLoaderIntegrationTest` 的测试方法未标注 `@Test`，因此 `mvn test` 默认不会实际启动容器。

### 如何在没有Docker的环境中运行测试？

如果您无法配置Docker环境，可以：

1. 排除依赖 Docker 的测试类运行其余测试：`mvn test -Dtest="!RagDataLoaderIntegrationTest"`
2. 评估测试（`RagEvaluationTest`、`FaithfulnessEvaluationTest`、`CorrectnessEvaluationTest`）在未设置 `SILICONFLOW_KEY` 时会自动跳过。

> 说明：`run-tests.bat` 实际执行的是 `mvn clean test` 与 `mvn jacoco:report`，未做任何测试排除；如后续启用 `RagDataLoaderIntegrationTest` 的测试方法，该脚本会因需要 Docker 而失败。脚本输出的报告位置为 `target/surefire-reports/` 与 `target/site/jacoco/index.html`。
