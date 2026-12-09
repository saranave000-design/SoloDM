"""Unisce i file quiz_sorgenti/*.json in app/src/main/assets/quiz_esami.json (formato compatto)."""
import json, glob, os, re
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ORDER = [("lav", "psicologia_del_lavoro", "Psicologia del lavoro"),
         ("ergo", "ergonomia_cognitiva", "Ergonomia cognitiva"),
         ("pens", "psicologia_pensiero", "Psicologia del pensiero"),
         ("met", "metodologia_ricerca_qualitativa", "Metodologia qualitativa")]
out = []
for sid, stem, nome in ORDER:
    files = glob.glob(os.path.join(ROOT, "quiz_sorgenti", f"quiz_{stem}_mod*.json"))
    files.sort(key=lambda f: int(re.search(r"mod(\d+)", f).group(1)))
    moduli, qs = [], []
    for f in files:
        d = json.load(open(f, encoding="utf-8"))
        m = int(d["modulo"])
        moduli.append({"n": m, "t": d["titolo_modulo"]})
        for q in d["domande"]:
            assert len(q["opts"]) == 4 and len(set(q["opts"])) == 4
            qs.append([m, q.get("argomento", ""), q["q"], q["opts"], q["why"]])
    out.append({"id": sid, "nome": nome, "moduli": moduli, "q": qs})
    print(nome, len(moduli), "moduli", len(qs), "domande")
json.dump({"materie": out}, open(os.path.join(ROOT, "app/src/main/assets/quiz_esami.json"), "w", encoding="utf-8"), ensure_ascii=False, separators=(",", ":"))
