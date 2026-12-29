<picture>
  <source media="(prefers-color-scheme: dark)" srcset=".github/assets/logo-dark.svg">
  <img src=".github/assets/logo.svg" alt="" height="40">
</picture>

# 勞動法規影響評估 Agent

[![CI](https://img.shields.io/github/actions/workflow/status/NAKANO9331/labor-law-impact/ci.yml?branch=main&label=CI&logo=githubactions&logoColor=white)](https://github.com/NAKANO9331/labor-law-impact/actions/workflows/ci.yml)
[![Java](https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white)](https://openjdk.org/)
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-4.2-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![Python](https://img.shields.io/badge/Python-3.13-3776AB?logo=python&logoColor=white)](https://www.python.org/)
[![LangGraph](https://img.shields.io/badge/LangGraph-1.3-1C3C3C?logo=langgraph&logoColor=white)](https://www.langchain.com/langgraph)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-17-4169E1?logo=postgresql&logoColor=white)](https://www.postgresql.org/)

法規修正後，找出公司工作規則有哪些條文要跟著改、何時要改完，並起草修正給法遵人員審閱。

例如陪產檢及陪產假由七日提高為十四日，公司規則卻寫「給予十日，優於法令規定」。系統會指出它已經低於新標準，並附上修正後的條文、法條依據與施行日。

**模型負責看懂文字與起草；法條、施行日、數字、權限與發布狀態由 Java 和資料庫控制。** 產出是審閱用草稿，不是法律意見。

![標準線、修訂標記與法條依據](.github/assets/review.png)

## 測評結果

| gpt-6-luna，2026-12-29 | 通過率 | 95% 區間 | 不用模型 |
|---|---|---|---|
| 沒有看過的保留題（6 題 × 5 次） | **87%** | 67%–100% | 50% |
| 全部題目（51 題 × 5 次） | **98%** | 95%–100% | 53% |

該改的條文全部抓到，重大錯誤 0 次；每份評估約 7 秒、0.0035 美元。

請一起看這些限制：題目與答案由作者撰寫，尚未經勞動法專業人員複核；只涵蓋三次真實修法；工作規則是自編範例。測評後補上的檢查只用離線重演驗證過。

消融評測：關掉 AI 初篩、只靠關鍵字掃描，通過率由 97% 降到 72%；關掉自動修正沒有可測得的差別。

## 架構

```mermaid
flowchart LR
  LAW[全國法規資料庫 JSON] --> DIFF
  RULE[公司工作規則 txt / docx] --> DIFF
  subgraph Java[Java：Spring Boot]
    DIFF[逐條比對、施行日、程式掃描] --> SNAP[固定快照與單次憑證]
    CHECK[查核、合併、補齊] --> REVIEW[法遵決定、核准者發布]
  end
  subgraph Py[Python：LangGraph]
    TRIAGE[初篩] --> DRAFT[逐條起草] --> NEW[判斷是否新增條文]
  end
  SNAP -- 唯讀 MCP 工具 --> TRIAGE
  NEW --> CHECK
  DRAFT <-. 查核不過，最多修兩次 .-> CHECK
  REVIEW --> DOC[修正條文對照表 docx]
```

| 目錄 | 內容 |
|---|---|
| `src/main/java/tw/lawflow/law` | 條文比對、數量正規化、施行日解析、哪些新增內容需要寫進工作規則 |
| `src/main/java/tw/lawflow/impact` | 任務、MCP server、草稿查核（`Checker`）、結果合併（`Merger`）、簽核 |
| `agent/lawagent` | LangGraph 流程、輸出格式、模型供應商、執行追蹤 |
| `eval` | 題庫、評分、標準答案驗證、中斷恢復與越權測試 |

## 設計重點

| 風險 | 做法 |
|---|---|
| 已公布但未施行，卻要求立即修改 | 逐條解析沿革中的施行日；未定時只能保存草案，不能發布 |
| 施行日解析有疑義 | 標為「需確認」，由人填入日期與依據，不猜 |
| 模型漏看條文 | 程式掃描另外跑一次；天數低於新標準、漏了某一級或新假別沒人提時，由程式補上草稿並註明 |
| 模型編造數字或引文 | 數量必須出自新條文或現行規則；引文必須逐字存在 |
| 只改寫法、沒提高標準 | 判定「低於新標準」時，草稿必須用到新條文的數量 |
| 已經合規仍一直建議補充 | 比對概念與數量：現有條文用別的說法寫過、修正前就有、只涉及補助或授權的，都不列入 |
| 工作規則裡藏指令 | Agent 工具全部唯讀，且只看得到該次評估的快照；token 綁定單次評估並會失效 |
| Agent 中途當掉 | 每項完成就寫入 checkpoint，重試只補未完成的項目；重啟期間連不上不算失敗，最多等 5 分鐘 |
| 一人包辦 | 法遵決定、核准者發布，資料庫稽核紀錄只能新增 |

`max_concurrency` 的陷阱：LangGraph 1.3.6 把保存結果的動作也排進同一個佇列，還有任務在等時，做完的項目不會落盤。本專案改用自己的 semaphore 限制模型呼叫，並有回歸測試。

`AGENT_ABLATION=triage,repair,checkpoint` 可逐項關閉功能，供消融評測使用。

這個專案刻意不加「經驗記憶」：每次修法的條文都不同，若讓模型參考「上次這條不用改」，可能反而漏掉真正要改的條文。

## 執行

需要 Java 21、Maven、Docker；匯入工具需要 Python 3.10 以上。

```bash
cp .env.example .env          # 填入 DB_PASSWORD、APP_USER_PASSWORD（至少 12 字元）
docker compose up -d
set -a; source .env; set +a   # Windows 請用 Git Bash 或 WSL
mvn spring-boot:run
```

匯入真實修法紀錄（另開終端機，同樣先載入 `.env`）：

```bash
git clone https://github.com/kong0107/mojLawSplitJSON /path/to/repo    # 需要完整歷史，不要加 --depth
python3 tools/import_laws.py history /path/to/repo --since 2025-10-01
```

開啟 http://localhost:8080，用 `legal` 登入，匯入 `samples/work-rules-sample.txt`（自編範例），選一次修法按「評估影響」。
發布要改用 `approver` 登入；兩個帳號的密碼都是 `APP_USER_PASSWORD`。

之後每月執行 `python3 tools/import_laws.py official`，從全國法規資料庫取得最新版。

### 啟用 Agent

沒有設定 Agent 時只做程式掃描。要啟用，先在 `.env` 填好 `AGENT_URL`、`AGENT_SECRET`、`LLM_*`，執行 `docker compose --profile agent up -d --build`，再重新載入 `.env` 並重啟 Java。

**模型供應商**由 `.env` 的 `LLM_PROVIDER` 決定，程式不用改：

| 設定值 | 說明 |
|---|---|
| `openai` | 走 Responses API。GPT-6 系列要同時推理與呼叫工具時必須如此；不在 OpenAI 端保存對話 |
| `azure` | 同上，另填 `LLM_BASE_URL` |
| `google` | 使用官方套件與原生結構化輸出 |
| `deepseek`、`xai`、`mistral`、`groq`、`qwen`、`moonshot`、`zhipu`、`openrouter`、`ollama` | 內建網址；海外或國內站不同時，用 `LLM_BASE_URL` 覆寫 |
| `compatible` | 其他相容 OpenAI Chat Completions 的端點，必填 `LLM_BASE_URL` |

設定後先執行連線檢查，會實際呼叫兩次模型並指出問題：

```bash
cd agent && pip install -r requirements.txt && python -m lawagent.llm
```

個別模型不支援某種輸出方式時，用 `LLM_STRUCTURED` 改成 `tool`、`schema` 或 `auto`。
目前以真實金鑰測過的是 `openai` 的 gpt-6-luna，其他供應商只用協定替身測過。

`LLM_BASE_URL` 指向本機模型時，把 `localhost` 改成 `host.docker.internal`。

**送出真實工作規則前，請先確認模型供應商的資料保留政策。**

## 執行追蹤

`TRACING=true` 時，Java 與 Agent 用 OpenTelemetry 送出同一條鏈路：背景任務 → Agent → 每個步驟 → 模型與工具呼叫。
看得到每一步花多少時間、多少 token、有沒有排隊或出錯。**不記錄提示詞、業務內容與金鑰**，例外只記類別、不記訊息。

```bash
docker compose --profile tracing up -d jaeger          # 介面在 http://localhost:16686
python eval/traceview.py                               # 或不用 Docker：簡易時間軸，http://localhost:4318
TRACING=true <照平常的方式啟動 Java 與 Agent>          # 收集端不在本機時，另設 OTLP_TRACES_URL
```

## 測試

```bash
mvn test                                                    # 自帶 PostgreSQL，不需要 Docker 或金鑰
(cd agent && pip install -r requirements-dev.txt && pytest)
python3 eval/law_eval.py selfcheck                       # 確認題目可解、錯誤答案會被抓到
```

- 中斷恢復：在作者的 Windows 電腦上強制終止服務，執行中的 100 個任務全部接續完成；斷點把額外的模型呼叫由 55% 降到 36%。連不上 Agent 時不消耗重試次數。
- 壓測：兩核心環境平均每秒 432 個請求時，各操作仍全部達標。
- 越權測試：假設 Agent 已被完全控制，74 次嘗試全部擋下。這是作者自行設計的情境，不等於滲透測試。

`src/test/java/tw/lawflow/CorpusProbe.java` 可用整個法規庫檢查施行日解析。

### 執行測評

依「執行」啟動服務與 Agent，使用全新的測試資料庫：

```bash
(cd agent && python -m lawagent.llm)                      # 確認金鑰與模型可用
python3 eval/law_eval.py selfcheck
python3 eval/law_eval.py agent --label my-run --split all --trials 5 --max-usd 3
```

- 每題寫明必須出現、不能出現與可接受的結果，由程式評分；同時看單次通過率與每次都對的比例，並附 95% 區間。
- 題目先用標準答案跑過整個系統，確認可解；評分程式也要能抓到錯誤答案。
- 看過錯誤的保留題就降為開發題，目前題庫全部是開發題；要取得新的保留題成績，須先寫新題目。

## 已知限制

- 只比對法律與命令，不含解釋函令、判決與團體協約。
- 規則已寫明「其餘依相關法令辦理」時，不要求照抄細節；這是作者採用的標準，需要專業人員確認。
- 工作規則不接受含表格的 docx。
- 只用 gpt-6-luna 測過品質；其他供應商只用協定替身測過連線。
- 帳號是固定兩組，正式使用要改接公司的 SSO。

## 資料來源

法規資料來自[全國法規資料庫](https://law.moj.gov.tw/)，歷史版本取自第三方整理的 [mojLawSplitJSON](https://github.com/kong0107/mojLawSplitJSON)。正式適用前，請以主管機關公布內容為準。
