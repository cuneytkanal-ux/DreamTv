#!/usr/bin/env python3
import json
import re
import urllib.request
import urllib.error
import ssl
from datetime import datetime, timezone

JSON_PATH = "kaynaklar.json"
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
CTX = ssl.create_default_context()
CTX.check_hostname = False
CTX.verify_mode = ssl.CERT_NONE

def check_url(url, timeout=7):
    try:
        req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "text/html"})
        with urllib.request.urlopen(req, timeout=timeout, context=CTX) as resp:
            final_url = resp.geturl().rstrip("/")
            code = resp.getcode()
            body = resp.read(40000).decode("utf-8", errors="ignore")
            if code and 200 <= code < 400 and len(body) > 500:
                # Ana domaini ayikla
                m = re.match(r"^(https?://[^/]+)", final_url)
                base = m.group(1) if m else url.rstrip("/")
                return True, base, body
    except Exception:
        pass
    return False, "", ""

def detect_dynamic_selectors(html):
    iframe_sel = "iframe[src], iframe[data-src]"
    if "data-litespeed-src" in html:
        iframe_sel += ", iframe[data-litespeed-src]"
    if "<video" in html:
        iframe_sel += ", video source[src], video[src]"
    return iframe_sel

def main():
    with open(JSON_PATH, "r", encoding="utf-8") as f:
        data = json.load(f)

    changed = False
    for prov in data.get("providers", []):
        if not prov.get("enabled", True):
            continue

        current_url = prov.get("baseUrl", "").rstrip("/")
        ok, final_base, html = check_url(current_url)

        if ok:
            if final_base and final_base != current_url:
                print(f"[YONLENDIRME] {prov['name']}: {current_url} -> {final_base}")
                prov["baseUrl"] = final_base
                changed = True
            new_sel = detect_dynamic_selectors(html)
            if new_sel != prov.get("iframeSelector"):
                prov["iframeSelector"] = new_sel
                changed = True
            continue

        print(f"[KAPALI] {prov['name']} ({current_url}) ulasilamiyor, yeni adres araniyor...")
        pattern = prov.get("domainPattern", "")

        # TLD taramasi (.nl, .cx, .to vb.)
        if "{tld}" in pattern and "candidateTlds" in prov:
            for tld in prov["candidateTlds"]:
                cand = pattern.replace("{tld}", tld)
                c_ok, c_base, c_html = check_url(cand)
                if c_ok:
                    print(f"[BULUNDU] {prov['name']} yeni domain: {c_base}")
                    prov["baseUrl"] = c_base
                    prov["iframeSelector"] = detect_dynamic_selectors(c_html)
                    changed = True
                    break

        # Sayisal domain taramasi (filmmodu17 -> 18, dizipal950 -> 951 vb.)
        elif "{num}" in pattern and "numRange" in prov:
            start_n, end_n = prov["numRange"]
            m_cur = re.search(r"(\d+)", current_url)
            if m_cur:
                start_n = max(start_n, int(m_cur.group(1)))
            for num in range(start_n, start_n + 25):
                cand = pattern.replace("{num}", str(num))
                c_ok, c_base, c_html = check_url(cand, timeout=5)
                if c_ok:
                    print(f"[BULUNDU] {prov['name']} yeni numara: {c_base}")
                    prov["baseUrl"] = c_base
                    prov["numRange"] = [num, num + 40]
                    prov["iframeSelector"] = detect_dynamic_selectors(c_html)
                    changed = True
                    break

    if changed:
        data["version"] = int(data.get("version", 1)) + 1
        data["lastUpdatedUtc"] = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        with open(JSON_PATH, "w", encoding="utf-8") as f:
            json.dump(data, f, indent=2, ensure_ascii=False)
        print("✅ kaynaklar.json guncellendi!")
    else:
        print("✓ Tum kaynaklar aktif ve guncel.")

if __name__ == "__main__":
    main()
