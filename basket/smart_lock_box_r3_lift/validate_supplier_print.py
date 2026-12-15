"""Audit delivered STL, Blender scenes and ZIP without rebuilding them."""
import hashlib
import json
import zipfile
from pathlib import Path

import bpy
import numpy as np
import trimesh
from mathutils import Vector

ROOT = Path(__file__).resolve().parent
OUT = ROOT / 'print_ready_supplier'
report = json.loads((OUT / 'print_manifest.json').read_text(encoding='utf-8'))
rows = {r['id']: r for r in report['parts']}
assert set(rows) == {'P01', 'P02', 'P03', 'P04'}
assert hashlib.sha256((ROOT / report['source']).read_bytes()).hexdigest() == report['source_sha256']
for row in rows.values():
    path = OUT / 'STL_print' / row['file']
    assert hashlib.sha256(path.read_bytes()).hexdigest() == row['sha256']
    mesh = trimesh.load_mesh(path, process=True)
    assert mesh.is_watertight and mesh.is_winding_consistent and mesh.volume > 0
    assert len(mesh.split(only_watertight=False)) == 1
    assert np.allclose(mesh.extents, row['dimensions_mm'], atol=1e-4)
    assert np.allclose(mesh.bounds[0], (0, 0, 0), atol=1e-5)

bpy.ops.wm.open_mainfile(filepath=str(OUT / 'r3_lift_printed_parts_only.blend'))
for scene_name in ('PRINTED_PARTS_CLOSED', 'PRINTED_PARTS_OPEN', 'INDIVIDUAL_PARTS_FULL_SIZE'):
    scene = bpy.data.scenes[scene_name]
    bpy.context.window.scene = scene
    scene.frame_set(1)
    scene.view_layers[0].update()
    depsgraph = bpy.context.evaluated_depsgraph_get()
    assert abs(scene.unit_settings.scale_length - .001) < 1e-9
    meshes = [obj for obj in scene.objects if obj.type == 'MESH']
    assert {obj.get('print_id') for obj in meshes} == set(rows) and len(meshes) == 4
    assert all(obj.get('kind') == 'print' for obj in meshes)
    if scene_name == 'PRINTED_PARTS_CLOSED':
        for obj in meshes:
            evaluated = obj.evaluated_get(depsgraph)
            points = np.array([evaluated.matrix_world @ Vector(p) for p in evaluated.bound_box])
            bounds = np.array([points.min(axis=0), points.max(axis=0)])
            assert np.allclose(bounds, rows[obj['print_id']]['assembly_bounds_mm'], atol=.001), (obj.name, bounds.tolist(), rows[obj['print_id']]['assembly_bounds_mm'])

sample_frames = (1, 48, 72, 108, 180, 240)
tracked_names = ('도어_본체', 'R3_single_weighing_tray', 'L_PQ12_rod_eye',
                 'LIFT_VERTICAL_27mm', 'SLIDER_Y_18mm')


def poses(path):
    bpy.ops.wm.open_mainfile(filepath=str(path))
    scene = bpy.context.scene
    values = {}
    for frame in sample_frames:
        scene.frame_set(frame)
        bpy.context.view_layer.update()
        for name in tracked_names:
            values[(frame, name)] = np.array(scene.objects[name].matrix_world).copy()
    return values


original = poses(ROOT / report['source'])
reference = poses(OUT / 'reference/r3_lift_mechanical_no_electronics.blend')
assert all(np.allclose(reference[key], value, atol=1e-6) for key, value in original.items())
assert not any(obj.type in ('MESH', 'CURVE', 'FONT')
               for obj in bpy.data.collections['L06_ELECTRONICS'].objects)
assert not any(obj.get('kind') in ('wire_route', 'annotation', 'reference')
               for obj in bpy.context.scene.objects)

inventory = json.loads((OUT / 'DELIVERY_FILES_SHA256.json').read_text(encoding='utf-8'))
with zipfile.ZipFile(ROOT / 'r3_lift_supplier_print.zip') as archive:
    assert archive.testzip() is None
    for item in inventory:
        data = (OUT / item['file']).read_bytes()
        assert hashlib.sha256(data).hexdigest() == item['sha256']
        assert archive.read('r3_lift_supplier_print/' + item['file']) == data
    archived_stls = [name for name in archive.namelist() if name.endswith('.stl')]
    assert len(archived_stls) == 4
    assert all('/STL_print/' in name for name in archived_stls)
print(json.dumps({'pass': True, 'delivered_stl_files': 4, 'printed_blender_scenes': 3,
                  'unchanged_reference_animation_transforms': len(original),
                  'source_unchanged': True, 'delivery_hashes_verified': len(inventory),
                  'zip_content_matches_delivery': True}, indent=2))
