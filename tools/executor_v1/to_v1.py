"""Convert executor JSONL (v0 format) to the v1 'compact lines' prompt format.

v1 user message = one compact JSON header line, then one line per element:
  {"subgoal":"...","goal":"...","last":[...],"pkg":"...","n":N,"trunc":false}
  e1 img d="Back" #back_button c @6,5
Fields per line (in order, optional ones omitted): id, role, "text"(<=60), d="desc"(<=40, dropped if == text),
#resource-id(<=24), flags, @cx,cy (centre in % of screen, 0-100), w=K (window index, only if not the screen's main window).
Ids are renumbered e1..eN by top-then-left of the box. Budget: element lines <= MAX_CHARS chars; over budget drop
non-interactive nodes farthest from any interactive node, then cut text to 40, then drop d; trunc=true.
Samples whose target element would be dropped are skipped (counted).
"""
import json, sys, re
SYSTEM_V1 = ("You are Freefall's executor. Given a subgoal and the current Android screen, one element per line: "
  "id role \"text\" d=\"desc\" #resource-id flags @x,y (centre, % of screen); flags: c=clickable l=long e=editable "
  "k=checkable K=checked s=scrollable F=focused x=disabled p=password. Reply with ONLY compact JSON "
  '{"a":[actions]}. Actions: {"tap":"eN"} {"tap":{"x":..,"y":..}} {"long_press":"eN"} '
  '{"type":{"id":"eN","text":".."}} {"scroll":{"dir":"up|down|left|right"}} {"key":"back|home|enter"} '
  '{"open_app":"App Name"} {"wait":{"until":"stable"}} {"done":".."} {"escalate":".."}')
MAX_CHARS = 3200   # ~900 tokens for this format
J = lambda s: json.dumps(s, ensure_ascii=False)
def inter(n): return any(c in n.get('f', '') for c in 'cles')
def render(n, tl=60, dl=40, keep_d=True, main=0):
    l, t, r, b = n['b']; p = [n['id'], n['r']]
    if n.get('t'): p.append(J(n['t'][:tl]))
    if keep_d and n.get('d') and n.get('d') != n.get('t'): p.append('d=' + J(n['d'][:dl]))
    if n.get('rid'): p.append('#' + n['rid'][:24])
    if n.get('f'): p.append(n['f'])
    p.append('@%d,%d' % (round((l + r) / 20), round((t + b) / 20)))
    if n.get('w', 0) != main: p.append('w=%d' % n.get('w', 0))
    return ' '.join(p)
def walk(x, f):
    if isinstance(x, dict): return {k: walk(v, f) if k != 'text' else v for k, v in x.items()}
    if isinstance(x, list): return [walk(v, f) for v in x]
    return f(x)
def ids_in(actions):
    out = set()
    walk(actions, lambda v: out.add(v) if isinstance(v, str) and re.fullmatch(r'e\d+', v) else v)
    return out
def convert(u, ans, with_remap=False):
    s = u['screen']; nodes = sorted(s['nodes'], key=lambda n: (n['b'][1], n['b'][0]))
    need = ids_in(ans['a']); trunc = s.get('trunc', False)
    ws = [n.get('w', 0) for n in nodes]; main = max(set(ws), key=ws.count) if ws else 0
    def size(ns, **kw): return sum(len(render(n, main=main, **kw)) + 1 for n in ns)
    kw = {}
    if size(nodes) > MAX_CHARS:
        trunc = True
        cent = lambda n: ((n['b'][0] + n['b'][2]) / 2, (n['b'][1] + n['b'][3]) / 2)
        I = [cent(n) for n in nodes if inter(n)]
        def far(n):
            x, y = cent(n); return min([abs(x - a) + abs(y - b) for a, b in I] or [0])
        drop = sorted([n for n in nodes if not inter(n) and n['id'] not in need], key=far, reverse=True)
        while drop and size(nodes) > MAX_CHARS:
            d = drop.pop(0); nodes = [n for n in nodes if n is not d]
        for kw in ({'tl': 40}, {'tl': 40, 'keep_d': False}):
            if size(nodes, **kw) <= MAX_CHARS: break
        while size(nodes, **kw) > MAX_CHARS:            # last resort: drop from the bottom, never a target
            cand = [n for n in nodes if n['id'] not in need]
            if not cand: break
            nodes = [n for n in nodes if n is not cand[-1]]
    if not need <= {n['id'] for n in nodes}: return None
    remap = {n['id']: f'e{i}' for i, n in enumerate(nodes, 1)}
    head = {k: u[k] for k in ('subgoal', 'goal', 'last') if k in u}
    head.update(pkg=s.get('pkg', ''), n=len(nodes), trunc=trunc)
    lines = [json.dumps(head, ensure_ascii=False, separators=(',', ':'))]
    lines += [render({**n, 'id': remap[n['id']]}, main=main, **kw) for n in nodes]
    fixed = walk(ans['a'], lambda v: remap.get(v, v) if isinstance(v, str) else v)
    out = '\n'.join(lines), json.dumps({'a': fixed}, ensure_ascii=False, separators=(',', ':'))
    return (out + (remap,)) if with_remap else out
if __name__ == '__main__':
    src, dst = sys.argv[1], sys.argv[2]; kept = skip = 0
    with open(dst, 'w') as fo:
        for line in open(src):
            r = json.loads(line); m = r['messages']
            out = convert(json.loads(m[1]['content']), json.loads(m[2]['content']))
            if out is None: skip += 1; continue
            r['messages'] = [{'role': 'system', 'content': SYSTEM_V1}, {'role': 'user', 'content': out[0]},
                             {'role': 'assistant', 'content': out[1]}]
            fo.write(json.dumps(r, ensure_ascii=False) + '\n'); kept += 1
    print(json.dumps({'src': src, 'kept': kept, 'skipped_target_dropped': skip}))
