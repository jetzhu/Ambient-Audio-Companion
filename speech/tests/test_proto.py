"""共用的小包:帧(5.3)、推钥匙、引擎键、调度头、管道消息。"""
from __future__ import annotations

import io
import json
import struct

import pytest

from aac_speech_proto import frames as fr
from aac_speech_proto import pipe
from aac_speech_proto.asr import build_asr_body, build_command, parse_result
from aac_speech_proto.messages import (HeadError, check_asr_head, client_id_of, decode_hash, engine_key, hkdf,
                                       http_token_of, is_job_id, job_bytes, new_job_id, new_node_key,
                                       split_engine_key)

JOB = new_job_id()


class FakeSealed:
    """测试用的"封着的"加密器(不加密,只是 sealed = True),看帧的标记核对。"""
    sealed = True

    def seal(self, job, direction, kind, flags, n, plain):
        return bytes(plain)

    def open(self, job, direction, kind, flags, n, payload):
        return payload


def test_roundtrip_unsealed():
    audio = bytes(range(256)) * 9000            # 2.3 MB:要拆成三帧
    body = build_asr_body(fr.UNSEALED, JOB, "stub@none+fp32+abcd", [audio[:1000], audio[1000:]],
                          content={"lang": "en", "context": {"hotwords": ["x"]}})
    frames = fr.read_all(fr.UNSEALED, job_bytes(JOB), fr.DIR_C2N, body, 10 << 20)
    kinds = [f.kind for f in frames]
    assert kinds[:2] == [fr.HEAD, fr.CONTENT] and set(kinds[2:]) == {fr.AUDIO}
    assert len(kinds) == 2 + 3
    assert all(f.flags & fr.FLAG_PLAIN for f in frames)
    assert [f.last for f in frames] == [False] * 4 + [True]
    assert b"".join(f.payload for f in frames[2:]) == audio
    head = json.loads(frames[0].payload)
    assert [it["bytes"] for it in head["items"]] == [1000, len(audio) - 1000]
    assert "lang" not in head and "context" not in head          # 调度头里没有内容


def test_incremental_feed_matches():
    body = build_asr_body(fr.UNSEALED, JOB, "e", [b"\x01\x00" * 5000])
    r = fr.FrameReader(fr.UNSEALED, job_bytes(JOB), fr.DIR_C2N, 1 << 20)
    got = []
    for i in range(0, len(body), 7):
        got += r.feed(body[i:i + 7])
    r.finish()
    assert [f.kind for f in got] == [fr.HEAD, fr.CONTENT, fr.AUDIO]


def test_truncated_and_trailing():
    body = build_asr_body(fr.UNSEALED, JOB, "e", [b"\0\0" * 100])
    with pytest.raises(fr.FrameError):
        fr.read_all(fr.UNSEALED, job_bytes(JOB), fr.DIR_C2N, body[:-3], 1 << 20)
    # 去掉最后一帧(含"最后"标记)= 被截断
    w = fr.FrameWriter(fr.UNSEALED, job_bytes(JOB), fr.DIR_C2N)
    partial = w.frame(fr.HEAD, b"{}") + w.frame(fr.AUDIO, b"\0\0")
    with pytest.raises(fr.FrameError, match="截断"):
        fr.read_all(fr.UNSEALED, job_bytes(JOB), fr.DIR_C2N, partial, 1 << 20)
    with pytest.raises(fr.FrameError):
        fr.read_all(fr.UNSEALED, job_bytes(JOB), fr.DIR_C2N, body + b"\x01", 1 << 20)


def test_length_checked_before_allocation():
    """只给一个帧头,len 超限:不等负载到,当场拒。"""
    r = fr.FrameReader(fr.UNSEALED, job_bytes(JOB), fr.DIR_C2N, 1 << 30)
    with pytest.raises(fr.FrameError, match="超限"):
        r.feed(struct.pack(">BBI", fr.AUDIO, fr.FLAG_PLAIN, fr.MAX_LEN + 1))
    with pytest.raises(fr.FrameError):
        fr.FrameWriter(fr.UNSEALED, job_bytes(JOB), fr.DIR_C2N).frame(fr.AUDIO, b"\0" * (fr.MAX_PLAIN + 1))


def test_total_limit():
    body = build_asr_body(fr.UNSEALED, JOB, "e", [b"\0\0" * 5000])
    with pytest.raises(fr.FrameError):
        fr.read_all(fr.UNSEALED, job_bytes(JOB), fr.DIR_C2N, body, 1000)


def test_plain_flag_must_match_sealing():
    plain_body = build_asr_body(fr.UNSEALED, JOB, "e", [b"\0\0"])
    with pytest.raises(fr.FrameError, match="封不封"):
        fr.read_all(FakeSealed(), job_bytes(JOB), fr.DIR_C2N, plain_body, 1 << 20)
    sealed_body = build_asr_body(FakeSealed(), JOB, "e", [b"\0\0"])
    with pytest.raises(fr.FrameError, match="封不封"):
        fr.read_all(fr.UNSEALED, job_bytes(JOB), fr.DIR_C2N, sealed_body, 1 << 20)
    assert len(fr.read_all(FakeSealed(), job_bytes(JOB), fr.DIR_C2N, sealed_body, 1 << 20)) == 3


def test_bad_kind_flags_and_key_frame():
    for kind, flags in [(0x7F, fr.FLAG_PLAIN | fr.FLAG_LAST), (fr.HEAD, 0x80 | fr.FLAG_PLAIN),
                        (fr.KEY, fr.FLAG_PLAIN | fr.FLAG_LAST)]:
        with pytest.raises(fr.FrameError):
            fr.read_all(fr.UNSEALED, job_bytes(JOB), fr.DIR_C2N, struct.pack(">BBI", kind, flags, 0), 1 << 20)


def test_result_parse_only_accepts_one_result_frame():
    w = fr.FrameWriter(fr.UNSEALED, job_bytes(JOB), fr.DIR_N2C)
    ok = w.frame(fr.RESULT, b'{"items": []}', last=True)
    assert parse_result(fr.UNSEALED, JOB, ok) == {"items": []}
    w = fr.FrameWriter(fr.UNSEALED, job_bytes(JOB), fr.DIR_N2C)
    with pytest.raises(fr.FrameError):
        parse_result(fr.UNSEALED, JOB, w.frame(fr.EVENT, b"{}", last=True))
    with pytest.raises(fr.FrameError):
        parse_result(fr.UNSEALED, JOB, b'{"items": []}')
    with pytest.raises(fr.FrameError):
        parse_result(FakeSealed(), JOB, ok)                # 封着的请求得到不封的结果 = 传输错误
    cmd = build_command(fr.UNSEALED, JOB, {"op": "cancel", "all": True})
    assert fr.read_all(fr.UNSEALED, job_bytes(JOB), fr.DIR_C2N, cmd, 1 << 20)[0].kind == fr.COMMAND


def test_hkdf_rfc5869_case1():
    okm = hkdf(bytes([0x0b] * 22), bytes(range(0xf0, 0xfa)), 42, salt=bytes(range(0x0d)))
    assert okm.hex() == ("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf"
                         "34007208d5b887185865")


def test_key_derivations():
    k = new_node_key()
    assert len(client_id_of(k)) == 32 and client_id_of(k) == client_id_of(k)
    assert http_token_of(k) != http_token_of(new_node_key())
    try:                                   # 有 cryptography 的话,和 household.py 的算法对一下
        from cryptography.hazmat.primitives import hashes
        from cryptography.hazmat.primitives.kdf.hkdf import HKDF
        from aac_speech_proto.messages import SALT, unb64u
        ref = HKDF(algorithm=hashes.SHA256(), length=32, salt=SALT, info=b"speech/id").derive(unb64u(k))
        assert ref.hex()[:32] == client_id_of(k)
    except ImportError:
        pass


def test_engine_key():
    k = engine_key("sensevoice-small", "c71f0ce00bec95b0" + "0" * 48, "int8", {"use_itn": True, "language": "auto"})
    assert k.startswith("sensevoice-small@c71f0ce00bec+int8+")
    assert split_engine_key(k)[0] == "sensevoice-small"
    assert decode_hash({"a": 1, "b": 2}) == decode_hash({"b": 2, "a": 1})
    assert engine_key("x", "a" * 64, "int8", {}) != engine_key("x", "a" * 64, "fp16", {})
    assert engine_key("x", "a" * 64, "int8", {"use_itn": True}) != engine_key("x", "a" * 64, "int8", {"use_itn": False})
    assert split_engine_key("stub@none+fp32+" + decode_hash({}))
    assert split_engine_key("nope") is None


def test_job_ids():
    j = new_job_id()
    assert is_job_id(j) and not is_job_id(j.upper()) and not is_job_id(j[:-1]) and not is_job_id("")


def test_check_head():
    good = {"priority": "live", "engine": "e", "items": [{"n": 0, "bytes": 32000, "ms": 1000}]}
    h = check_asr_head(good, 30, 1 << 20)
    assert h["audioBytes"] == 32000 and h["priority"] == "live"
    bad = [
        ({**good, "priority": "urgent"}, "bad_request"),
        ({**good, "items": []}, "bad_request"),
        ({**good, "items": [{"n": 0, "bytes": 3}]}, "bad_request"),
        ({**good, "items": [{"n": 0, "bytes": 31 * 32000}]}, "too_large"),
        ({**good, "items": [{"n": 0, "bytes": 32000}] * 2}, "bad_request"),
        ({**good, "items": [{"n": i, "bytes": 20 * 32000} for i in range(3)]}, "too_large"),
        ({**good, "audio": {"codec": "flac"}}, "unsupported"),
        ({**good, "task": "tts"}, "unsupported"),
        ({**good, "drop": ["xyz"]}, "bad_request"),
        ({**good, "items": [{"n": 0, "bytes": 32000, "ms": 5000}]}, "bad_request"),
        ({**good, "audio": [1]}, "bad_request"),                   # 不是一张表:400,不是 500
        ({**good, "audio": "pcm"}, "bad_request"),
        ({**good, "items": [{"n": i, "bytes": 0} for i in range(1001)]}, "too_large"),   # 段数封顶:结果要装得下一帧
    ]
    for head, code in bad:
        with pytest.raises(HeadError) as ei:
            check_asr_head(head, 30, 1 << 20)
        assert ei.value.code == code


def test_pipe_roundtrip():
    buf = io.BytesIO()
    pipe.write_sync(buf, {"op": "asr", "items": [1, 2]}, b"\x01\x02\x03")
    pipe.write_sync(buf, {"op": "ping"})
    buf.seek(0)
    h, p = pipe.read_sync(buf)
    assert h == {"op": "asr", "items": [1, 2]} and p == bytearray(b"\x01\x02\x03")
    h, p = pipe.read_sync(buf)
    assert h == {"op": "ping"} and p == bytearray()
    with pytest.raises(EOFError):
        pipe.read_sync(buf)
    bad = io.BytesIO(struct.pack(">II", pipe.MAX_HEAD + 1, 0))
    with pytest.raises(pipe.PipeError):
        pipe.read_sync(bad)


def test_check_content():
    import json
    from aac_speech_proto.messages import MAX_CONTENT, check_content
    assert check_content({}) == {}
    ok = {"lang": "zh", "context": {"hotwords": ["李工", "ornith"], "prompt": None}}
    assert check_content(ok) is ok
    lone = json.loads('{"context": {"hotwords": ["\\ud800AACSECRET"]}}')   # 落单的代理码(表情符号被切了一半)
    bad = [[1], "x", {"lang": 3}, {"lang": ""}, {"lang": "x" * 17}, {"context": []}, {"context": {"hotwords": "x"}},
           {"context": {"hotwords": [1]}}, {"context": {"hotwords": ["x" * 101]}},
           {"context": {"hotwords": ["x"] * 1001}}, {"context": {"prompt": 3}}, {"stub": []}, lone]
    for c in bad:
        with pytest.raises(HeadError) as ei:
            check_content(c)
        assert ei.value.code == "bad_request", c
    big = {"context": {"prompt": "x" * 4000}, "other": "y" * MAX_CONTENT}
    with pytest.raises(HeadError) as ei:
        check_content(big)
    assert ei.value.code == "too_large"
