"""引擎出字以后的整理(textfix.py):纯函数,不要模型。"""
from __future__ import annotations

import pytest

from aac_speech_worker.engines import textfix
from aac_speech_worker.engines.textfix import en_case_1, lang_from_text, xasr_punct_1


@pytest.mark.parametrize("raw,want", [
    ("AND SO MY FELLOW AMERICANS", "And so my fellow americans"),
    ("我们用GPU跑", "我们用GPU跑"),                       # C13:以汉字为主的句子里短的缩写照原样
    ("用GPU跑", "用GPU跑"),                               # 复审:短句里一个缩写的字母比汉字多,也还是以汉字为主
    ("打开WIFI", "打开WIFI"),
    ("这个API呢", "这个API呢"),
    ("打开TENSORFLOW", "打开tensorflow"),                 # 长的一串照样改小写
    ("I USE 微信 EVERY DAY", "I use 微信 every day"),       # 以英文为主的句子里夹的中文不动
    ("我们用TENSORFLOW跑模型", "我们用tensorflow跑模型"),   # 长的一串改成小写
    (" i THINK ", "I think"),
    ("今天天气很好", "今天天气很好"),
    ("WHAT I MEAN IS  THIS", "What I mean is this"),
    ("I'M HERE", "I'm here"),
    ("", ""),
])
def test_en_case_1(raw, want):
    assert en_case_1(raw) == want
    assert en_case_1(en_case_1(raw)) == en_case_1(raw)      # 再整理一遍不变


def test_en_case_1_counts_words_not_letters():
    # 按词比:一个汉字一个、一串字母一个
    assert textfix.word_share("用GPU跑") == pytest.approx(1 / 3)
    assert textfix.word_share("AND SO MY") == 1.0 and textfix.word_share("") == 0.0
    # 汉字 6 个、英文词 3 个:以汉字为主,五个字母以内的照原样(C13 的取舍:分不出缩写和普通的词)
    assert en_case_1("今天我们讨论 MODEL IS GOOD") == "今天我们讨论 MODEL IS GOOD"
    # 汉字 2 个、英文词 3 个:以英文为主(60 %,不到 80 %):全改小写,头一个字母不动
    assert en_case_1("这个 MODEL IS GOOD") == "这个 model is good"
    # 英文词占 80 % 以上:头一个字母大写
    assert en_case_1("这 MODEL IS VERY GOOD") == "这 Model is very good"


def test_xasr_punct():
    assert xasr_punct_1("你好 , 世界") == "你好 , 世界"          # 半角逗号不动
    assert xasr_punct_1("你好 ， 世界 。") == "你好，世界。"
    assert xasr_punct_1("hello ，  world") == "hello，world"


@pytest.mark.parametrize("text,lang", [
    ("今天天气很好", "zh"), ("and so my fellow americans", "en"), ("我们今天用GPU跑了一整天的模型训练", "zh"),
    ("今天我们讨论 model is good", None), ("这个 model is good", "en"), ("", None), ("123 ,.", None),
])
def test_lang_from_text(text, lang):
    assert lang_from_text(text) == lang


def test_rules_are_named():
    assert set(textfix.RULES) == {"en-case-1", "xasr-punct-1"}
    assert textfix.apply(None, "ABC") == "ABC"
