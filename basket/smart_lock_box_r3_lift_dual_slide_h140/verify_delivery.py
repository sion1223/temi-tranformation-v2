"""Final read-only check of the print-only scene and delivered links/archive."""
import collections
import hashlib
from html.parser import HTMLParser
import json
from pathlib import Path
from urllib.parse import unquote, urlparse
import zipfile

import bpy
from PIL import Image

ROOT = Path(__file__).resolve().parent
OUT = ROOT / 'print_ready'
manifest = json.loads((OUT / 'print_manifest.json').read_text(encoding='utf-8'))
bpy.ops.wm.open_mainfile(filepath=str(OUT / 'printed_parts_only.blend'))
scene = bpy.context.scene
objects = [o for o in scene.objects if o.type in {'MESH', 'CURVE', 'FONT'}]
assert len(objects) == sum(r['quantity'] for r in manifest['parts']) == 133
assert all(o.type == 'MESH' and o.get('kind') == 'print' for o in objects)
assert collections.Counter(o.get('print_id') for o in objects) == {r['id']: r['quantity'] for r in manifest['parts']}
assert abs(scene.unit_settings.scale_length-.001) < 1e-9
assert scene.frame_start == 1 and scene.frame_end == 240

class Links(HTMLParser):
    def __init__(self):
        super().__init__()
        self.checked = 0
    def handle_starttag(self, tag, attrs):
        for name, value in attrs:
            if name not in {'src', 'href'} or urlparse(value).scheme or value.startswith('#'):
                continue
            assert (OUT / unquote(value)).is_file(), value
            self.checked += 1

links = Links()
links.feed((OUT / '업체전달서.html').read_text(encoding='utf-8'))
gif = Image.open(OUT / 'preview/05_internal_motion.gif')
# Pillow coalesces identical held poses and preserves their total duration.
assert gif.n_frames >= 15
inventory = json.loads((OUT / 'DELIVERY_FILES_SHA256.json').read_text(encoding='utf-8'))
with zipfile.ZipFile(ROOT / 'r3_lift_dual_slide_H140_flush_STL.zip') as archive:
    assert archive.testzip() is None
    for row in inventory:
        local = (OUT / row['file']).read_bytes()
        assert hashlib.sha256(local).hexdigest() == row['sha256']
        assert archive.read('r3_lift_dual_slide_H140_flush_STL/'+row['file']) == local
result = {'pass': True, 'print_only_meshes': len(objects), 'production_stl_types': len(manifest['parts']),
          'no_electronics_or_purchased_parts_in_print_scene': True, 'html_local_links_checked': links.checked,
          'gif_frames': gif.n_frames, 'delivered_hashes_and_zip_files_checked': len(inventory),
          'zip_bytes': (ROOT / 'r3_lift_dual_slide_H140_flush_STL.zip').stat().st_size}
(ROOT / 'validation/delivery.json').write_text(json.dumps(result, indent=2)+'\n', encoding='utf-8')
print(json.dumps(result, indent=2))
