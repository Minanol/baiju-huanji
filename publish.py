import json, base64, subprocess, os, tempfile, sys
tok = os.environ['GH_TOKEN']
repo = 'Minanol/baiju-huanji'
MSG = '白驹换机 v1.13：新增短信、通话记录迁移，应用「文件」选项，修复热点端连着 WiFi 时无法识别'
BODY = ("## 更新内容\n\n"
        "- 新增「短信」「通话记录」分类：按号码分组、按最近时间排序，接收端直接写入系统短信库与通话记录库\n"
        "- 应用行新增「文件」勾选项（微信、企业微信、QQ、电建通、钉钉、WPS、飞书等）：包含主动保存到公共目录的文件（如 Download/QQ）\n"
        "- 分类标签除「传应用」外去掉「传」字\n"
        "- 修复热点端连着 WiFi 时对端识别不到的问题\n\n"
        "完整说明见 README。")


def api(method, path, data=None, raw=None, ctype='application/json'):
    cmd = ['curl', '-sS', '-X', method, '-H', 'Authorization: Bearer ' + tok,
           '-H', 'Accept: application/vnd.github+json', 'https://api.github.com' + path]
    f = None
    if data is not None:
        f = tempfile.NamedTemporaryFile('w', encoding='utf-8', delete=False, suffix='.json', newline='')
        json.dump(data, f, ensure_ascii=False)
        f.close()
        cmd += ['-H', 'Content-Type: application/json', '--data-binary', '@' + f.name]
    elif raw is not None:
        cmd += ['-H', 'Content-Type: ' + ctype, '--data-binary', '@' + raw]
    out = subprocess.check_output(cmd, text=True, encoding='utf-8')
    if f:
        os.unlink(f.name)
    try:
        return json.loads(out)
    except Exception:
        raise RuntimeError(out[:400])


ref = api('GET', f'/repos/{repo}/git/ref/heads/main')
head = ref['object']['sha']
commit = api('GET', f'/repos/{repo}/git/commits/{head}')
base_tree = commit['tree']['sha']
print('head', head[:10])
files = subprocess.check_output(['git', 'diff-tree', '--no-commit-id', '--name-only', '-r', 'HEAD'], text=True).split()
tree = []
for p in files:
    raw = open(p, 'rb').read()
    b = api('POST', f'/repos/{repo}/git/blobs', {'content': base64.b64encode(raw).decode(), 'encoding': 'base64'})
    if 'sha' not in b:
        raise RuntimeError(f'blob fail {p}: {b}')
    tree.append({'path': p, 'mode': '100644', 'type': 'blob', 'sha': b['sha']})
    print('blob', p, b['sha'][:8])
nt = api('POST', f'/repos/{repo}/git/trees', {'base_tree': base_tree, 'tree': tree})
nc = api('POST', f'/repos/{repo}/git/commits', {'message': MSG, 'tree': nt['sha'], 'parents': [head]})
up = api('PATCH', f'/repos/{repo}/git/refs/heads/main', {'sha': nc['sha'], 'force': False})
print('main ->', up.get('object', {}).get('sha', '')[:10], up.get('message', ''))

rel = api('POST', f'/repos/{repo}/releases', {'tag_name': 'v1.13', 'target_commitish': 'main', 'name': '白驹换机 v1.13', 'body': BODY})
if 'id' not in rel:
    print('release fail', rel)
    sys.exit(1)
print('release', rel['html_url'])
a = api('POST', f'/repos/{repo}/releases/{rel["id"]}/assets?name=BaijuHuanji-v1.13.apk', raw='dist/BaijuHuanji-v1.13.apk',
        ctype='application/vnd.android.package-archive')
print('asset', a.get('name'), a.get('size'), a.get('browser_download_url'), a.get('message'))
