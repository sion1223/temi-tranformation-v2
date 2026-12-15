"""Inspect actual files in the final archive and print-only scene."""
import hashlib,json,sys,zipfile
from collections import Counter
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import unquote,urlparse
import bpy,numpy as np,trimesh
from PIL import Image
ROOT=Path(__file__).resolve().parent
OUT=ROOT/'print_ready'
ZIP=ROOT/'r3_single_left_floor_return_H129_STL.zip'
m=json.loads((OUT/'print_manifest.json').read_text(encoding='utf-8'))
v=json.loads((OUT/'validation/geometry.json').read_text(encoding='utf-8'))
assert v['pass'] and len(v['solid_collision_frames_checked'])==240
inventory=json.loads((OUT/'DELIVERY_FILES_SHA256.json').read_text(encoding='utf-8'))
for row in inventory:
    p=OUT/row['file'];assert p.stat().st_size==row['bytes'] and hashlib.sha256(p.read_bytes()).hexdigest()==row['sha256'],row['file']
with zipfile.ZipFile(ZIP) as archive:
    assert archive.testzip() is None
    root=ZIP.stem+'/'
    expected={root+r['file'] for r in inventory}|{root+'DELIVERY_FILES_SHA256.json'}
    assert set(archive.namelist())==expected
    for r in inventory:assert hashlib.sha256(archive.read(root+r['file'])).hexdigest()==r['sha256']
for r in m['parts']:
    mesh=trimesh.load_mesh(OUT/'STL_print'/r['file'],process=True)
    assert mesh.is_watertight and mesh.is_winding_consistent and len(mesh.split())==1 and mesh.volume>0
    assert np.allclose(mesh.bounds[0],0,atol=1e-5)
    assert np.allclose(mesh.extents,r['dimensions_mm'],atol=1e-4)
class Links(HTMLParser):
    def __init__(self):super().__init__();self.targets=[]
    def handle_starttag(self,tag,attrs):
        for k,value in attrs:
            if k in ('src','href'):self.targets.append(value)
links=Links();links.feed((OUT/'업체전달서.html').read_text(encoding='utf-8'))
for target in links.targets:
    parsed=urlparse(target)
    if not parsed.scheme and parsed.path:assert (OUT/unquote(parsed.path)).is_file(),target
gif=Image.open(OUT/'preview/05_internal_motion.gif')
assert gif.n_frames>=15
preview_sizes={p.name:list(Image.open(p).size) for p in (OUT/'preview').glob('*.png')}
bpy.ops.wm.open_mainfile(filepath=str(OUT/'printed_parts_only.blend'))
scene=bpy.context.scene
meshes=[o for o in scene.objects if o.type=='MESH']
assert len(meshes)==138 and all(o.get('kind')=='print' and o.get('print_id') for o in meshes)
counts=Counter(o['print_id'] for o in meshes)
assert counts==Counter({r['id']:r['quantity'] for r in m['parts']})
assert scene.unit_settings.scale_length==np.float32(.001)
bpy.ops.wm.open_mainfile(filepath=str(ROOT/'r3_single_left_floor_return.blend'))
scene=bpy.context.scene
assert 'C_LOAD_CELL_L6D_3kg' in scene.objects and 'RIGHT_LOCK_RESERVED_8x36x20' in scene.objects
assert not any('S_RIGHT_SLAT' in o.name or 'S_GUARD_DECK' in o.name for o in scene.objects)
all_bounds=[]
scene.frame_set(1);bpy.context.view_layer.update()
for o in scene.objects:
    if o.type=='MESH':all_bounds.extend([o.matrix_world@vv.co for vv in o.data.vertices])
vertices=np.asarray(all_bounds)
assert np.allclose(vertices.min(axis=0),(0,0,-9),atol=.002)
assert np.allclose(vertices.max(axis=0),(255,324,120),atol=.002)
report={'pass':True,'archive':ZIP.name,'archive_bytes':ZIP.stat().st_size,
        'archive_sha256':hashlib.sha256(ZIP.read_bytes()).hexdigest(),'archive_crc_pass':True,
        'hashed_files_checked':len(inventory),'stl_types':len(m['parts']),'printed_piece_count':len(meshes),
        'print_only_meshes_have_print_ids':True,'html_local_links_checked':len(links.targets),
        'gif_frames':gif.n_frames,'preview_sizes':preview_sizes,'assembly_bounds_mm':[vertices.min(axis=0).tolist(),vertices.max(axis=0).tolist()],
        'outside_mm':(vertices.max(axis=0)-vertices.min(axis=0)).tolist(),'physical_tested':False}
(ROOT/'validation/delivery.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
print(json.dumps(report,ensure_ascii=False,indent=2),flush=True)
