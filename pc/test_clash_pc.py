# v2.7：Clash 已接进界面与遥控 kind
import ap2_pc as pc
assert tuple(int(x) for x in pc.VERSION.split(".")) >= (2, 7)
assert pc.clash_pc is not None
ok, r = pc.execute("clash", "status")
assert ok and "核心" in r, r
ok, r = pc.execute("clash", "help")
assert ok and r
# UI regression: system proxy has a dedicated visible toggle, actions use a 2-column grid.
from pathlib import Path
gui_source = (Path(__file__).resolve().parent / "ap2_gui.py").read_text(encoding="utf-8")
clash_ui = gui_source.split('elif cat == "Clash":', 1)[1].split('elif cat == "外观":', 1)[0]
assert 'row(c, "系统代理"' in clash_ui
assert 'toggle_system_proxy' in clash_ui
assert 'action_button.grid(' in clash_ui
assert 'btns.grid_columnconfigure(1, weight=1)' in clash_ui
assert '("开系统代理", "proxy-on")' not in clash_ui
assert '("关系统代理", "proxy-off")' not in clash_ui

# Status text must inspect the live OS proxy state, not only AP's ownership flag.
clash_source = (Path(__file__).resolve().parent / "clash_pc.py").read_text(encoding="utf-8")
status_method = clash_source.split("    def status(self):", 1)[1].split("    def test_connectivity", 1)[0]
assert 'self.proxy_store.read()' in status_method
assert '状态暂不可读取' in status_method
assert '由 Windows/其他程序设置' in status_method

# Proxy updates verify registry writes and roll back partial changes.
proxy_method = clash_source.split("    def set_system_proxy(self, on):", 1)[1].split("    # ---------- 状态 / 测连通 ----------", 1)[0]
assert "actual = self.proxy_store.read()" in proxy_method
assert "self.proxy_store.write(before)" in proxy_method
assert "自动恢复也失败" in proxy_method


# True rule mode: CN direct, foreign via proxy, MATCH last.
import clash_pc as _clash
_cfg = _clash.build_config_text(7890, 19090, "s")
assert "mode: rule" in _cfg
assert "DOMAIN-SUFFIX,cn,DIRECT" in _cfg
assert "DOMAIN-SUFFIX,360.com,DIRECT" in _cfg
assert "DOMAIN-SUFFIX,baidu.com,DIRECT" in _cfg
assert "RULE-SET,ap-direct,DIRECT" in _cfg
assert "RULE-SET,ap-cncidr,DIRECT" in _cfg
assert "DOMAIN-SUFFIX,jsdelivr.net,DIRECT" in _cfg
assert "GEOIP" not in _cfg and "GEOSITE" not in _cfg
_rules = [l.strip() for l in _cfg.splitlines() if l.strip().startswith("- ")]
assert _rules[-1] == "- MATCH,AP上网", _rules[-1]
assert _cfg.index("DOMAIN-SUFFIX,cn,DIRECT") < _cfg.index("MATCH,AP上网")
assert "国内直连" in clash_source

print("test_clash_pc ok")
