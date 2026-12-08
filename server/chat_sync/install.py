"""Install the reviewed sync service behind Nginx. Run as root on Ubuntu.

Use the server.py next to this file from a pinned, tested repository commit.
No credentials are printed, committed, or sent to a third-party service.
"""
import argparse
import grp
import ipaddress
import json
import os
from pathlib import Path
import pwd
import secrets
import shutil
import sqlite3
import subprocess
import time
import uuid


def run(*args):
    subprocess.run(args, check=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--public-ip', required=True)
    args = parser.parse_args()
    address = str(ipaddress.IPv4Address(args.public_ip))
    if os.geteuid() != 0:
        raise SystemExit('Run as root')
    os.umask(0o077)
    source = Path(__file__).with_name('server.py')
    compile(source.read_text(), str(source), 'exec')
    try:
        account = pwd.getpwnam('operit-sync')
    except KeyError:
        run('useradd', '--system', '--user-group', '--home-dir', '/srv/operit/sync', '--shell', '/usr/sbin/nologin', 'operit-sync')
        account = pwd.getpwnam('operit-sync')
    group = grp.getgrnam('operit-sync').gr_gid
    config = Path('/etc/operit-chat-sync'); config.mkdir(exist_ok=True, mode=0o750)
    os.chown(config, 0, group); config.chmod(0o750)
    data = Path('/srv/operit/sync/data'); data.mkdir(parents=True, exist_ok=True, mode=0o700)
    os.chown(data, account.pw_uid, group); data.chmod(0o700)
    program = Path('/opt/operit-chat-sync'); program.mkdir(exist_ok=True, mode=0o755); program.chmod(0o755)
    credential_file = config / 'secrets.json'
    if not credential_file.exists():
        credential_file.write_text(json.dumps(dict(subject=str(uuid.uuid4()), token=secrets.token_urlsafe(48))))
    credential_file.chmod(0o640); os.chown(credential_file, 0, group)
    credentials = json.loads(credential_file.read_text())
    cert = config / 'server.crt'; key = config / 'server.key'
    if not cert.exists() and not key.exists():
        run('openssl', 'req', '-x509', '-newkey', 'rsa:3072', '-sha256', '-nodes', '-days', '3650',
            '-keyout', str(key), '-out', str(cert), '-subj', '/CN=Operit private chat sync',
            '-addext', f'subjectAltName=IP:{address}', '-addext', 'extendedKeyUsage=serverAuth')
    if not cert.exists() or not key.exists():
        raise SystemExit('Incomplete existing TLS pair; no credential was replaced')
    run('openssl', 'x509', '-in', str(cert), '-noout', '-checkip', address)
    key.chmod(0o600); cert.chmod(0o644)
    target = program / 'server.py'
    if target.exists():
        # App-consistent local recovery point before a service update. Not an off-server backup.
        backup = Path('/srv/operit/sync/recovery') / time.strftime('%Y%m%d-%H%M%S')
        backup.mkdir(parents=True, mode=0o700)
        shutil.copy2(target, backup / 'server.py')
        if (data / 'sync.sqlite3').exists():
            with sqlite3.connect(data / 'sync.sqlite3') as src, sqlite3.connect(backup / 'sync.sqlite3') as dst:
                src.backup(dst)
    shutil.copy2(source, target); target.chmod(0o644)
    Path('/etc/systemd/system/operit-chat-sync.service').write_text('''[Unit]
Description=Operit private chat synchronization
After=network.target
[Service]
User=operit-sync
Group=operit-sync
ExecStart=/usr/bin/python3 /opt/operit-chat-sync/server.py --data /srv/operit/sync/data --secrets /etc/operit-chat-sync/secrets.json
Restart=on-failure
RestartSec=5
UMask=0077
NoNewPrivileges=true
PrivateTmp=true
ProtectSystem=strict
ProtectHome=true
ReadWritePaths=/srv/operit/sync/data
MemoryMax=512M
LimitNOFILE=1024
[Install]
WantedBy=multi-user.target
''')
    nginx = Path('/etc/nginx/conf.d/operit-chat-sync.conf')
    previous = nginx.read_bytes() if nginx.exists() else None
    nginx.write_text(f'''limit_req_zone $binary_remote_addr zone=operit_sync_api:10m rate=10r/s;
server {{
    listen 443 ssl;
    server_name {address};
    ssl_certificate {cert};
    ssl_certificate_key {key};
    ssl_protocols TLSv1.2 TLSv1.3;
    client_max_body_size 64m;
    access_log off;
    location /v1/ {{
        limit_req zone=operit_sync_api burst=40 nodelay;
        limit_req_status 429;
        proxy_pass http://127.0.0.1:8765;
        proxy_read_timeout 60s;
        proxy_request_buffering off;
    }}
    location / {{ return 404; }}
}}
''')
    try:
        run('nginx', '-t')
    except subprocess.CalledProcessError:
        if previous is None: nginx.unlink()
        else: nginx.write_bytes(previous)
        raise
    run('systemctl', 'daemon-reload')
    run('systemctl', 'enable', '--now', 'operit-chat-sync')
    run('systemctl', 'restart', 'operit-chat-sync')
    run('systemctl', 'reload', 'nginx')
    connection = config / 'phone-connection.json'
    connection.write_text(json.dumps(dict(protocol=1, endpoint=f'https://{address}',
        subject=credentials['subject'], token=credentials['token'], certificate=cert.read_text()), ensure_ascii=False, indent=2))
    connection.chmod(0o600)
    print('Service installed. Private phone configuration: /etc/operit-chat-sync/phone-connection.json')
    print('Open only TCP 443 in the host and cloud firewall. Keep SSH closed.')


if __name__ == '__main__':
    main()
