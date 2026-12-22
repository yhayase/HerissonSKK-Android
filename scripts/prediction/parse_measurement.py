#!/usr/bin/env python3
"""測定ログを検証し、本文を含まない集計を出力します。"""
import argparse
from bisect import bisect_right
import json
import re
import sys

TRIAL = re.compile(r'^(qwerty|ten)-(traditional|extended)-(cold|warm)-(80|200)$')
FIELDS = {
    'BEGIN': 'start_ms keys vocabulary_ready outstanding_tasks', 'KEY': 'index start_ms main_cpu_ns duration_ms',
    'WORK': 'start_ms cpu_ns prefixes completed dictionary_calls repository_calls history_calls sql_reads',
    'VOCAB': 'start_ms cpu_ns completed', 'CANDIDATES': 'count',
    'KEY_START': 'index', 'UI': 'name count cpu_ns',
    'END': 'end_ms keys main_cpu_ns process_cpu_ms active_workers outstanding_tasks text_ok',
    'DRAIN': 'main_cpu_ns process_cpu_ms outstanding_tasks', 'ERROR': 'reason',
}

def parse(log, trial):
    match = TRIAL.fullmatch(trial)
    if not match:
        raise ValueError('試行名が不正です')
    records = []
    for line in log.splitlines():
        found = re.search(r'\bSKKP\s*(?:\(\s*\d+\))?\s*:\s*(BEGIN|KEY_START|KEY|WORK|VOCAB|CANDIDATES|UI|END|DRAIN|ERROR)\s+(.*)', line)
        if not found:
            continue
        kind, body = found.groups()
        pairs = body.split()
        fields = dict(p.split('=', 1) for p in pairs if '=' in p)
        if fields.get('trial') != trial:
            continue
        required = ('trial pid time_ms ' + FIELDS[kind]).split()
        if any(k not in fields for k in required):
            raise ValueError('必須項目がありません: ' + kind)
        for key in required:
            if key not in ('trial', 'name', 'reason', 'vocabulary_ready', 'completed', 'text_ok'):
                if int(fields[key]) < 0:
                    raise ValueError('負の値があります: ' + kind)
        records.append((kind, fields))
    if any(k == 'ERROR' for k, _ in records):
        raise ValueError('測定エラー: ' + next(f['reason'] for k, f in records if k == 'ERROR'))
    def one(kind):
        found = [f for k, f in records if k == kind]
        if len(found) != 1:
            raise ValueError('記録が一件ではありません: ' + kind)
        return found[0]
    begin, end, drain = (one(k) for k in ('BEGIN', 'END', 'DRAIN'))
    drain_index = next(i for i, (kind, _) in enumerate(records) if kind == 'DRAIN')
    if any(kind in ('WORK', 'VOCAB', 'CANDIDATES', 'KEY_START', 'KEY', 'UI', 'END') for kind, _ in records[drain_index + 1:]):
        raise ValueError('排出後に処理が記録されました')
    if len({f['pid'] for _, f in records}) != 1:
        raise ValueError('複数のプロセス ID が記録されました')
    start, finish = int(begin['start_ms']), int(end['end_ms'])
    if not (start <= finish <= int(drain['time_ms'])):
        raise ValueError('測定区間が不正です')
    keys = [f for k, f in records if k == 'KEY']
    expected = 75 if match[1] == 'qwerty' else 38
    if int(begin['keys']) != expected or int(end['keys']) != expected or [int(f['index']) for f in keys] != list(range(1, expected + 1)):
        raise ValueError('打鍵数または順序が不正です')
    if int(begin['outstanding_tasks']) != 0 or int(drain['outstanding_tasks']) != 0:
        raise ValueError('区間の境界に未完了処理があります')
    if end['text_ok'] != 'true':
        raise ValueError('エディターの文字列が一致しません')
    if match[2] == 'extended' and begin['vocabulary_ready'] != str(match[3] == 'warm').lower():
        raise ValueError('語彙の準備状態が不正です')
    if match[2] == 'extended' and match[3] == 'warm' and not any(
        kind == 'VOCAB' and fields['completed'] == 'true'
        and int(fields['start_ms']) < start and int(fields['time_ms']) <= start
        for kind, fields in records
    ):
        raise ValueError('測定前の語彙初期化完了が記録されていません')
    result = {'trial': trial, 'keys': expected, 'duration_ms': finish-start,
              'main_cpu_ns': int(end['main_cpu_ns']), 'process_cpu_ms': int(end['process_cpu_ms']),
              'drain_main_cpu_ns': int(drain['main_cpu_ns']), 'drain_process_cpu_ms': int(drain['process_cpu_ms']),
              'active_workers_at_end': int(end['active_workers'])}
    starts = [int(f['start_ms']) for f in keys]
    if starts != sorted(starts) or any(not start <= at < finish for at in starts):
        raise ValueError('打鍵時刻が不正です')
    result['key_gaps_ms'] = [b-a for a,b in zip(starts, starts[1:])]
    result['key_duration_ms'] = [int(f['duration_ms']) for f in keys]
    result['key_main_cpu_ns'] = [int(f['main_cpu_ns']) for f in keys]
    # 非空候補への更新時刻から直前の合成打鍵の発行時刻を引きます。
    # 非同期処理の起点や画面提示の時刻は表しません。
    result['nonempty_candidate_update_proxy_ms'] = []
    for kind, fields in records:
        if kind == 'CANDIDATES' and int(fields['count']) > 0:
            at = int(fields['time_ms'])
            index = bisect_right(starts, at) - 1
            if index >= 0 and at < finish:
                result['nonempty_candidate_update_proxy_ms'].append(at - starts[index])
    ui = [f for k, f in records if k == 'UI']
    if ui:
        if len({f['name'] for f in ui}) != len(ui):
            raise ValueError('UI 集計が重複しています')
        result['ui_inclusive'] = {f['name']: {'count': int(f['count']), 'cpu_ns': int(f['cpu_ns'])} for f in ui}
    if any(k == 'KEY_START' or (k == 'CANDIDATES' and 'digest' in f) for k, f in records):
        # 同じミリ秒のイベントもログ記録順で打鍵に対応させます。
        state = {'count': 0, 'digest': None}
        key_order = []
        active_key = False
        seen_keys = []
        for kind, fields in records:
            if kind == 'CANDIDATES':
                digest = fields.get('digest', '')
                if not re.fullmatch(r'[0-9a-f]{64}', digest):
                    raise ValueError('候補ダイジェストが不正です')
                count = int(fields['count'])
                state = {'count': count, 'digest': digest if count else None}
            elif kind == 'KEY_START':
                if active_key:
                    key_order.append(state)
                seen_keys.append(int(fields['index']))
                active_key = True
            elif kind == 'END':
                if active_key:
                    key_order.append(state)
                active_key = False
        if seen_keys != list(range(1, expected + 1)) or len(key_order) != expected:
            raise ValueError('候補照合の打鍵順が不正です')
        result['key_candidate_order'] = key_order
    for name, lo, hi in [('prelude', -1, start), ('measured', start, finish), ('drain', finish, int(drain['time_ms'])+1)]:
        section = [(k,f) for k,f in records if lo <= int(f.get('start_ms', f['time_ms'])) < hi]
        work = [f for k,f in section if k == 'WORK']
        vocab = [f for k,f in section if k == 'VOCAB']
        result[name] = {'work_count': len(work), 'worker_cpu_ns': sum(int(f['cpu_ns']) for f in work),
                        'vocabulary_cpu_ns': sum(int(f['cpu_ns']) for f in vocab),
                        'vocabulary_attempts': len(vocab), 'vocabulary_completed': sum(f['completed'] == 'true' for f in vocab),
                        'work_completed': sum(f['completed'] == 'true' for f in work),
                        'candidate_updates': sum(k == 'CANDIDATES' for k,_ in section),
                        **{key: sum(int(f[key]) for f in work) for key in ('prefixes','dictionary_calls','repository_calls','history_calls','sql_reads')}}
    return result

if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('trial')
    parser.add_argument('log')
    args = parser.parse_args()
    try:
        with open(args.log, encoding='utf-8') as source:
            print(json.dumps(parse(source.read(), args.trial), ensure_ascii=False, indent=2))
    except (ValueError, OSError) as exc:
        print(str(exc), file=sys.stderr)
        sys.exit(1)
