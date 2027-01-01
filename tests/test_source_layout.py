import re,unittest
from collections import Counter
from html.parser import HTMLParser
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
class Ids(HTMLParser):
    def __init__(self):super().__init__();self.ids=[]
    def handle_starttag(self,tag,attrs):self.ids.extend(v for k,v in attrs if k=="id")
class LayoutSourceTests(unittest.TestCase):
    def test_static_ids_and_script_references(self):
        p=Ids();p.feed((ROOT/"web/index.html").read_text())
        ids=Counter(p.ids)
        self.assertFalse([k for k,v in ids.items() if v!=1])
        refs=set(re.findall(r"\$\('([a-zA-Z0-9_-]+)'\)",(ROOT/"web/app.js").read_text()))
        self.assertFalse(refs-set(ids)-{"connected-pulse"})

if __name__=="__main__":unittest.main()
