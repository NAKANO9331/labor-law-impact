"""模型輸出格式。形狀由這裡保證，內容由 Java 的 Checker 查核。"""
from typing import Literal

from pydantic import BaseModel, Field


class Verdict(BaseModel):
    changeNo: str = Field(description="修正編號，例如 C1")
    relevantRuleNos: list[str] = Field(description="可能受影響的工作規則條號；沒有就填空清單")
    missingRule: bool = Field(description="修正新增了員工可以主張的權利或必須遵守的義務，而且沒有任何一條工作規則處理這個主題時為 true")


class Triage(BaseModel):
    """每個修正剛好一筆判斷，不可遺漏。"""

    verdicts: list[Verdict]


class Draft(BaseModel):
    """對一條現有工作規則的判斷與修改草稿。"""

    issue: Literal["BELOW_STANDARD", "CONFLICT", "OUTDATED_WORDING", "INCOMPLETE", "NO_IMPACT", "OUT_OF_SCOPE"] = Field(
        description="BELOW_STANDARD 低於新標準；CONFLICT 牴觸；OUTDATED_WORDING 只有用語過時；INCOMPLETE 少了這次新增的內容；NO_IMPACT 不受影響，包括優於法令；OUT_OF_SCOPE 明確牴觸某項法定保障，但不是這次修正造成的；單純無關請用 NO_IMPACT")
    quote: str | None = Field(default=None, description="有問題的原文，必須逐字摘自現行工作規則")
    basis: str | None = Field(default=None, description="INCOMPLETE 必填：逐字摘自 newText、oldText 沒有、而且這條規則沒有涵蓋的那一句")
    proposedText: str | None = Field(default=None, description="修正後的完整條文內容，不含條號；NO_IMPACT 與 OUT_OF_SCOPE 時留空")
    note: str | None = Field(default=None, description="判斷理由，200 字以內")


class NewRule(BaseModel):
    """判斷要不要為一項修正新增一條工作規則。"""

    issue: Literal["MISSING", "NO_IMPACT"] = Field(description="MISSING 需要新增；NO_IMPACT 不需要，包括現有條文已經處理這個主題")
    basis: str | None = Field(default=None, description="MISSING 必填：逐字摘自 newText，說明這次新增了哪一項員工的權利或義務")
    proposedText: str | None = Field(default=None, description="新增條文的內容，不含條號；NO_IMPACT 時留空")
    note: str | None = Field(default=None, description="判斷理由，200 字以內")
