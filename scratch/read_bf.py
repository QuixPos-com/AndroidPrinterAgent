with open(r"c:\src\printerAgentApp\scratch\package\lib\epos-2.23.0.js", "r", encoding="utf-8", errors="ignore") as f:
    text = f.read()

start = text.find("var blowfish")
if start != -1:
    print(text[start:start+1200])
else:
    start2 = text.find("blowfish=")
    print(text[start2:start2+1200])

