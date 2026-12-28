#!/usr/bin/env python3
# Copyright 2026 Tornbergs Consulting AB
# SPDX-License-Identifier: Apache-2.0
"""DPS load test using Python's standard library. No automatic retries."""
import argparse
import base64
import collections
from concurrent.futures import ThreadPoolExecutor
import csv
import getpass
import json
import math
from pathlib import Path
import ssl
import statistics
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None  # Do not forward credentials to a redirect target.


def percentile(values, fraction):
    return sorted(values)[max(0, math.ceil(len(values) * fraction) - 1)]


def send(url, auth, context, timeout, request_id, body=None):
    headers = {'Authorization': auth, 'Accept': 'application/json', 'X-Correlation-ID': request_id}
    data = None
    if body is not None:
        data = json.dumps(body).encode('utf-8')
        headers['Content-Type'] = 'application/json'
    request = urllib.request.Request(url, data=data, headers=headers,
                                     method='GET' if body is None else 'POST')
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}),
        urllib.request.HTTPSHandler(context=context), NoRedirect())
    started = time.perf_counter()
    status, code, retry_after = 0, 'CLIENT_ERROR', ''
    try:
        try:
            response = opener.open(request, timeout=timeout)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            status = response.code
            retry_after = response.headers.get('Retry-After', '')
            raw = response.read(65536)
        try:
            result = json.loads(raw)
            code = str(result.get('code') or result.get('status') or 'NO_CODE') if isinstance(result, dict) else 'UNEXPECTED_JSON'
        except (ValueError, UnicodeError):
            code = 'NON_JSON_RESPONSE'
    except Exception as error:
        code = 'CLIENT_' + type(error).__name__  # No exception messages/bodies/credentials.
    return dict(request_id=request_id, http_status=status, code=code,
                duration_ms=round((time.perf_counter() - started) * 1000, 2), retry_after=retry_after)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--url', required=True, help='Full HTTPS provisioning endpoint')
    p.add_argument('--bind-dn', required=True, help='Allowed AD service account DN')
    trust = p.add_mutually_exclusive_group()
    trust.add_argument('--ca', help='PEM CA certificate/bundle for DPS HTTPS')
    trust.add_argument('--insecure', action='store_true', help='LAB ONLY: skip DPS certificate validation')
    p.add_argument('--mode', choices=['connection', 'membership'], default='connection')
    p.add_argument('--target', help='dps.target-name; required for membership')
    user = p.add_mutually_exclusive_group()
    user.add_argument('--user-dn')
    user.add_argument('--user-guid')
    group = p.add_mutually_exclusive_group()
    group.add_argument('--group-dn')
    group.add_argument('--group-guid')
    p.add_argument('--concurrency', type=int, nargs='+', default=[1, 8, 16, 32, 64, 1])
    p.add_argument('--requests', type=int, default=128, help='Requests per phase')
    p.add_argument('--timeout', type=float, default=60, help='Socket timeout, not a hard overall deadline')
    p.add_argument('--pause', type=float, default=2, help='Seconds between phases')
    p.add_argument('--output', default='dps-load-results.csv')
    a = p.parse_args()
    url = urllib.parse.urlsplit(a.url)
    if url.scheme != 'https' or not url.hostname or url.username or url.password or url.query or url.fragment:
        p.error('Use an HTTPS URL without embedded credentials, query or fragment')
    if any(n < 1 or n > 256 for n in a.concurrency) or a.requests < 1 or a.timeout <= 0 or a.pause < 0:
        p.error('Concurrency must be 1..256; requests/timeout positive; pause nonnegative')
    if a.mode == 'membership' and not (a.target and (a.user_dn or a.user_guid) and (a.group_dn or a.group_guid)):
        p.error('Membership requires --target, --user-dn/--user-guid and --group-dn/--group-guid')
    output = Path(a.output)
    if output.exists():
        p.error('Output exists; choose a different --output filename')
    context = ssl.create_default_context(cafile=a.ca)
    if a.insecure:
        context.check_hostname = False
        context.verify_mode = ssl.CERT_NONE
        print('LAB: DPS HTTPS validation disabled. DPS-to-AD TLS settings are unchanged.')
    if a.mode == 'membership':
        print('Membership mode ADDS the user to the group if absent. Use dedicated lab objects.')
    password = getpass.getpass('AD service account password: ')
    auth = 'Basic ' + base64.b64encode((a.bind_dn + ':' + password).encode('utf-8')).decode('ascii')
    del password
    run = 'load-' + uuid.uuid4().hex[:12]
    print('Run ID:', run)
    probe = send(a.url, auth, context, a.timeout, run + '-preflight')
    if probe['http_status'] != 200 or probe['code'] != 'DIRECTORY_READY':
        print('Preflight failed: HTTP {http_status}, {code}. No load sent.'.format(**probe))
        return 1
    print('Preflight: LDAP TLS and bind succeeded.')
    fields = ['phase', 'concurrency', 'request_id', 'http_status', 'code', 'duration_ms', 'retry_after']
    failed = False
    with output.open('x', newline='', encoding='utf-8') as stream:
        writer = csv.DictWriter(stream, fieldnames=fields)
        writer.writeheader()
        for phase, concurrency in enumerate(a.concurrency, 1):
            if phase > 1:
                time.sleep(a.pause)
            def invoke(index):
                request_id = '{}-p{}-{}'.format(run, phase, index)
                body = None
                if a.mode == 'membership':
                    body = dict(changeItemId=str(9000000000000000000 + phase * a.requests + index),
                        target=a.target, requestType='ADD_PERMISSION_TO_USER',
                        user={'dn': a.user_dn} if a.user_dn else {'guid': a.user_guid},
                        group={'dn': a.group_dn} if a.group_dn else {'guid': a.group_guid})
                return send(a.url, auth, context, a.timeout, request_id, body)
            started = time.perf_counter()
            with ThreadPoolExecutor(max_workers=concurrency) as executor:
                rows = list(executor.map(invoke, range(1, a.requests + 1)))
            elapsed = time.perf_counter() - started
            for row in rows:
                writer.writerow(dict(row, phase=phase, concurrency=concurrency))
            stream.flush()
            durations = [row['duration_ms'] for row in rows]
            counts = collections.Counter('{}:{}'.format(row['http_status'], row['code']) for row in rows)
            print('Phase {} | callers={} requests={} throughput={:.1f}/s median={:.1f}ms p95={:.1f}ms max={:.1f}ms'.format(
                phase, concurrency, len(rows), len(rows) / elapsed, statistics.median(durations),
                percentile(durations, .95), max(durations)))
            print('  ' + ', '.join('{}={}'.format(key, count) for key, count in sorted(counts.items())))
            successful = [row['duration_ms'] for row in rows if row['http_status'] == 200]
            if successful:
                print('  HTTP 200 latency: median={:.1f}ms p95={:.1f}ms'.format(
                    statistics.median(successful), percentile(successful, .95)))
            failed |= any(row['http_status'] != 200 and not
                (row['http_status'] == 503 and row['code'] == 'SERVICE_BUSY') for row in rows)
    recovery = send(a.url, auth, context, a.timeout, run + '-recovery')
    print('Recovery: HTTP {http_status}, {code}, {duration_ms}ms'.format(**recovery))
    print('Results:', output)
    print('No automatic retries. SERVICE_BUSY is measured overload, not a script failure.')
    return int(failed or recovery['http_status'] != 200 or recovery['code'] != 'DIRECTORY_READY')


if __name__ == '__main__':
    raise SystemExit(main())
