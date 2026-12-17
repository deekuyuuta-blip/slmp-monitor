"""アプリの更新（PC版）。GitHub の「pc-latest」リリースから新しい exe を取ってきて入れ替える。"""
import os
import subprocess
import sys
import threading
import urllib.request
from tkinter import messagebox

BASE = "https://github.com/deekuyuuta-blip/slmp-monitor/releases/download/pc-latest/"
PAGE = "https://github.com/deekuyuuta-blip/slmp-monitor/releases/tag/pc-latest"


def _ver(s):
    try:
        return tuple(int(x) for x in s.strip().split("."))
    except ValueError:
        return (0,)


def _get(url, progress=None):
    with urllib.request.urlopen(url, timeout=30) as r:
        total = int(r.headers.get("Content-Length") or 0)
        out = bytearray()
        while True:
            b = r.read(65536)
            if not b:
                break
            out += b
            if progress and total:
                progress(len(out) * 100 // total)
        return bytes(out)


def cleanup_old():
    """前回の更新で残った古い exe を消す（起動時に呼ぶ）"""
    if getattr(sys, "frozen", False):
        old = sys.executable + ".old"
        try:
            if os.path.exists(old):
                os.remove(old)
        except OSError:
            pass


def check(root, app_name, version, before_restart=None):
    """更新を確認し、新しい版があれば確認のうえ入れ替えて再起動する"""
    def after(fn, *a):
        root.after(0, lambda: fn(*a))

    def work():
        try:
            latest = _get(BASE + "pc-version.txt").decode("utf-8").strip()
        except Exception as e:
            after(messagebox.showerror, app_name,
                  "最新版を確認できません。インターネットにつながっているか確認してください。\n\n%s" % e)
            return
        after(ask, latest)

    def ask(latest):
        if _ver(latest) <= _ver(version):
            messagebox.showinfo(app_name, "最新版です（%s）" % version, parent=root)
            return
        if not getattr(sys, "frozen", False):
            messagebox.showinfo(app_name, "新しい版 %s があります（今 %s）。\nPython から起動しているので、"
                                "git pull などで更新してください。\n%s" % (latest, version, PAGE), parent=root)
            return
        if not messagebox.askyesno(app_name, "新しい版があります。\n\n今: %s\n新: %s\n\n"
                                   "更新するとアプリが再起動し、PLCとの通信がいったん止まります。"
                                   "機械を操作していないときに行ってください。\n（画面データ・設定はそのまま残ります）\n\n更新しますか？"
                                   % (version, latest), parent=root):
            return
        root.title("%s — ダウンロード中…" % app_name)
        threading.Thread(target=download, daemon=True).start()

    def download():
        try:
            data = _get(BASE + "SLMPMonitor.exe",
                        lambda p: after(root.title, "%s — ダウンロード中… %d%%" % (app_name, p)))
            if len(data) < 1000000 or data[:2] != b"MZ":
                raise IOError("ダウンロードしたファイルが正しくありません")
            exe = sys.executable
            new, old = exe + ".new", exe + ".old"
            with open(new, "wb") as f:
                f.write(data)
            if os.path.exists(old):
                os.remove(old)
            os.replace(exe, old)      # 実行中の exe も名前の変更はできる
            try:
                os.replace(new, exe)
            except OSError:
                os.replace(old, exe)  # 失敗したら元に戻す
                raise
        except Exception as e:
            after(messagebox.showerror, app_name, "更新できませんでした。\n\n%s" % e)
            after(root.title, app_name)
            return
        after(restart)

    def restart():
        if before_restart:
            try:
                before_restart()
            except Exception:
                pass
        # PyInstaller（1ファイル版）は、子プロセスに親の展開先フォルダ（_MEI…）を引き継がせる。
        # 親が終わるとそのフォルダが消え、新しいアプリが後から部品を読めなくなるので、
        # 引き継ぎ用の環境変数を消して、新しいexeに自分で展開し直させる。
        env = {k: v for k, v in os.environ.items() if not k.upper().startswith(("_MEI", "_PYI"))}
        env["PYINSTALLER_RESET_ENVIRONMENT"] = "1"
        subprocess.Popen([sys.executable], close_fds=True, env=env, cwd=os.path.dirname(sys.executable))
        try:
            root.destroy()
        except Exception:
            pass
        os._exit(0)

    threading.Thread(target=work, daemon=True).start()
