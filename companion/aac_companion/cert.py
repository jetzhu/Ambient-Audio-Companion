"""持久自签 TLS 证书(slice 4,分层信任 §5.2)。

首次启动生成自签证书存 data/cert.pem + data/key.pem(像 instance.json 一样持久),
之后重启/IP 变都不变 → SHA-256 指纹稳定,手机配对时 pin 住该指纹(TOFU)。
CN/OU 内嵌实例 id 便于识别。手机端按指纹校验(不靠公共 CA / 主机名),故 SAN 仅占位。
"""
from __future__ import annotations

import datetime
import os
from pathlib import Path


def _private(path: Path) -> None:
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass


def generate_or_load_cert(data_dir: Path, instance_id: str) -> tuple[str, str, str]:
    """返回 (cert_path, key_path, fingerprint_sha256_hex)。缺失则生成。"""
    cert_path = data_dir / "cert.pem"
    key_path = data_dir / "key.pem"

    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import rsa
    from cryptography.x509.oid import NameOID

    if cert_path.exists() and key_path.exists():
        _private(key_path)  # 早先的版本建的私钥谁都能读:收紧
        cert = x509.load_pem_x509_certificate(cert_path.read_bytes())
        return str(cert_path), str(key_path), cert.fingerprint(hashes.SHA256()).hex()

    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([
        x509.NameAttribute(NameOID.COMMON_NAME, "aac-companion"),
        x509.NameAttribute(NameOID.ORGANIZATIONAL_UNIT_NAME, instance_id),
    ])
    # 校验靠指纹 pin,不看有效期/CA;给个宽区间避免任何时钟边界问题
    not_before = datetime.datetime(2020, 1, 1, tzinfo=datetime.timezone.utc)
    not_after = datetime.datetime(2099, 1, 1, tzinfo=datetime.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(not_before)
        .not_valid_after(not_after)
        .add_extension(
            x509.SubjectAlternativeName([x509.DNSName("aac-companion"), x509.DNSName("localhost")]),
            critical=False,
        )
        .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
        .sign(key, hashes.SHA256())
    )
    cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    fd = os.open(key_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)  # 私钥只有自己能读
    with os.fdopen(fd, "wb") as f:
        f.write(key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.TraditionalOpenSSL,
            serialization.NoEncryption(),
        ))
    _private(key_path)
    return str(cert_path), str(key_path), cert.fingerprint(hashes.SHA256()).hex()
