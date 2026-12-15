"""Build an unscaled, unsplit supplier print kit from the R3-LIFT Blender model.

Run with Blender 4.5 and numpy, trimesh 4.7.4, manifold3d 3.2.1, networkx 3.5.
Only the explicit polymer enclosure allowlist is exported. Purchased parts,
the aluminium load path, POM ramps and thin sheet guards stay out of print STL.
Evaluated meshes are united at existing contacts; no hulls or scaling. A known
inaccessible internal lid cavity is filled and recorded as an explicit repair.
"""
import csv
import hashlib
import itertools
import json
from pathlib import Path

import bpy
import manifold3d as md
import numpy as np
import trimesh
from mathutils import Matrix, Vector

ROOT = Path(__file__).resolve().parent
SOURCE = ROOT / 'smart_lock_box_r3_lift.blend'
OUT = ROOT / 'print_ready_supplier'
STL = OUT / 'STL_print'
REFERENCE = OUT / 'reference'
for directory in (STL, REFERENCE, OUT / 'preview'):
    directory.mkdir(parents=True, exist_ok=True)

SHELL = [
    'R3_base_255x324', 'R3_right_wall', '셸_격납슬롯내벽',
    'L_front_wall', 'L_rear_wall', 'L_right_lower_extension',
    'L_right_top_seal', 'L_left_outer_wall', 'L_slot_inner_extension',
    'L_guide_lower_support_6', 'L_guide_lower_support_312',
    *[f'L_deck_post_{x}_{y}' for x in (37, 224) for y in (185, 300)],
    *[f'L_limit_switch_{part}_{x}' for x in (58, 210)
      for part in ('backplate', 'foot')],
    *[f'L_switch_mount_{name}' for name in
      ('latch_retracted', 'latch_extended', 'panel', 'deck', 'closed', 'stowed')],
]
GROUPS = [
    ('P01', 'enclosure', '일체형 케이스', SHELL),
    ('P02', 'lid', '수동 격납 덮개', ['도어_본체']),
    ('P03', 'service_panel', '전면 정비 패널',
     ['L_captive_service_panel', 'L_panel_internal_ear_29', 'L_panel_internal_ear_229']),
    ('P04', 'guard_deck', '고정 보호판', ['L_fixed_guard_deck']),
]
PRINT_NAMES = {name for _, _, _, names in GROUPS for name in names}
if len(PRINT_NAMES) != sum(len(g[3]) for g in GROUPS):
    raise ValueError('A source object was assigned to two print parts')


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def object_mesh(obj):
    evaluated = obj.evaluated_get(bpy.context.evaluated_depsgraph_get())
    data = evaluated.to_mesh()
    try:
        data.calc_loop_triangles()
        mesh = trimesh.Trimesh(
            [tuple(evaluated.matrix_world @ v.co) for v in data.vertices],
            [tuple(t.vertices) for t in data.loop_triangles], process=True)
    finally:
        evaluated.to_mesh_clear()
    mesh.merge_vertices(digits_vertex=5)
    mesh.remove_unreferenced_vertices()
    return mesh


def solid(mesh, name):
    if not mesh.is_watertight or not mesh.is_winding_consistent or mesh.volume <= 0:
        raise ValueError(f'{name}: source mesh is not a closed positive solid')
    result = md.Manifold(md.Mesh(np.asarray(mesh.vertices, dtype=np.float32),
                                 np.asarray(mesh.faces, dtype=np.uint32)))
    if result.status() != md.Error.NoError or result.volume() <= 0:
        raise ValueError(f'{name}: manifold conversion failed: {result.status()}')
    return result


def mesh_from_solid(value):
    # Re-triangulate coplanar unions before float32 STL serialization. This
    # removes Boolean ancestry T-junctions without thickening or scaling parts.
    data = value.as_original().simplify(1e-5).to_mesh()
    mesh = trimesh.Trimesh(np.asarray(data.vert_properties)[:, :3],
                           np.asarray(data.tri_verts), process=True)
    mesh.merge_vertices(digits_vertex=5)
    mesh.update_faces(mesh.nondegenerate_faces(height=1e-7))
    mesh.update_faces(mesh.unique_faces())
    mesh.remove_unreferenced_vertices()
    return mesh


def print_orientation(mesh, keep_upright=False):
    """Rigid rotations only. Keep the enclosure on its original bottom face."""
    candidates = []
    for perm in itertools.permutations(range(3)):
        for signs in itertools.product((-1, 1), repeat=3):
            rotation = np.eye(3)[list(perm)] * np.array(signs)[:, None]
            if np.linalg.det(rotation) < .9:
                continue
            if keep_upright and not np.allclose(rotation[2], [0, 0, 1]):
                continue
            vertices = mesh.vertices @ rotation.T
            low, high = vertices.min(axis=0), vertices.max(axis=0)
            faces = vertices[mesh.faces]
            bottom = np.all(np.abs(faces[:, :, 2] - low[2]) < .001, axis=1)
            contact = float(mesh.area_faces[bottom].sum())
            score = (round(float(high[2]-low[2]), 4), -round(contact, 4),
                     tuple(rotation.flatten()))
            candidates.append((score, rotation, low))
    _, rotation, low = min(candidates, key=lambda item: item[0])
    transform = np.eye(4)
    transform[:3, :3], transform[:3, 3] = rotation, -low
    result = mesh.copy()
    result.apply_transform(transform)
    return result, transform


def electronic(obj):
    return (any(c.name == 'L06_ELECTRONICS' for c in obj.users_collection)
            and not obj.name.endswith(('_standoff', '_standoff.001'))) or (
        obj.get('kind') == 'wire_route')


def exclusion(obj):
    name = obj.name
    if electronic(obj):
        return '전자부품·스위치·배선', '구매 또는 전장 조립; 출력하지 않음'
    if '_standoff' in name:
        return '기판 스페이서', '나사식 절연 스페이서 구매; 현재 외형에는 체결 구멍이 없음'
    if obj.get('kind') in ('reference', 'annotation') or obj.type == 'FONT':
        return '표시·참고 형상', '제작 부품 아님'
    if name.startswith('L_moving_skirt_'):
        return '0.8 mm PC/PET 판재', '판재 절단; 무게를 재는 적재판에만 부착'
    if name.startswith('L_POM_ramp_'):
        return 'POM-C 가공 램프', '기존 경사면·마찰 조건 유지; CNC 별도 제작'
    if obj.get('kind') == 'purchased_envelope':
        return '구매 기구 부품', obj.get('part', '') or '모터·축·베어링·잠금장치·나사 등 구매품'
    return '금속 가공 기구 부품', '원설계 알루미늄/금속·하중 전달 부품 유지; 별도 가공'


bpy.ops.wm.open_mainfile(filepath=str(SOURCE))
bpy.context.preferences.filepaths.save_version = 0
scene = bpy.context.scene
scene.frame_set(1)
bpy.context.view_layer.update()
source_hash = sha(SOURCE)
missing = PRINT_NAMES - set(scene.objects.keys())
if missing:
    raise ValueError(f'Missing required R3-LIFT parts: {missing}')
inventory = json.loads((ROOT / 'object_inventory.json').read_text(encoding='utf-8'))
inventory_by_name = {item['name']: item for item in inventory}
source_meshes, source_checks = {}, []
for name in sorted(PRINT_NAMES):
    obj = scene.objects[name]
    if obj.type != 'MESH' or electronic(obj) or obj.get('kind') == 'purchased_envelope':
        raise ValueError(f'{name}: allowlist contains a nonprintable object')
    mesh = object_mesh(obj)
    expected = np.array(inventory_by_name[name]['bounds_mm'])
    error = float(np.abs(mesh.bounds - expected).max())
    if error > .01:
        raise ValueError(f'{name}: evaluated source differs from R3-LIFT inventory: {error} mm')
    source_meshes[name] = mesh
    source_checks.append({'object': name, 'inventory_bounds_error_mm': error,
                          'kind': obj.get('kind', ''),
                          'evaluated_world_bounds_mm': mesh.bounds.tolist()})

# Capture the existing lid pose; the printed-only review is not a new mechanism.
lid_down = scene.objects['도어_본체'].matrix_world.copy()
scene.frame_set(108)
bpy.context.view_layer.update()
lid_delta_up = scene.objects['도어_본체'].matrix_world @ lid_down.inverted()
scene.frame_set(1)
bpy.context.view_layer.update()

excluded, removed = [], []
for obj in list(scene.objects):
    if obj.type not in ('MESH', 'CURVE', 'FONT') or obj.name in PRINT_NAMES:
        continue
    category, note = exclusion(obj)
    excluded.append({'object': obj.name, 'category': category, 'note': note,
                     'kind': obj.get('kind', '')})
    if electronic(obj) or '_standoff' in obj.name or obj.get('kind') in ('reference', 'annotation') or obj.type == 'FONT':
        removed.append(obj.name)
        bpy.data.objects.remove(obj, do_unlink=True)
scene['electronics_removed'] = True
scene['purpose'] = 'Assembly reference only. Motors, metal parts and hardware are not to be printed.'
scene.frame_set(108)
bpy.ops.wm.save_as_mainfile(filepath=str(REFERENCE / 'r3_lift_mechanical_no_electronics.blend'), compress=True)

rows, meshes, union_checks, repairs = [], [], [], []
for part_id, stem, title, names in GROUPS:
    united = md.Manifold()
    for name in names:
        united = united + solid(source_meshes[name], name)
    original_union = united
    original_volume = float(united.volume())
    components = united.decompose()
    # The inherited lid contains a completely enclosed 3.1 x 3.1 x 3.2 mm
    # negative-volume cavity. Fill only that inaccessible void, preserving the
    # exterior surface and every hole connected to the exterior. This avoids
    # trapping support/powder/resin in the supplied print geometry.
    cavities = [c for c in components if c.volume() < 0]
    positive = [c for c in components if c.volume() > 0]
    if cavities:
        if part_id != 'P02' or len(positive) != 1 or len(cavities) != 1:
            raise ValueError(f'{part_id}: unexpected enclosed cavities')
        bounds = mesh_from_solid(cavities[0]).bounds
        if not np.allclose(bounds, [[7.45, 154.45, 102.4], [10.55, 157.55, 105.6]], atol=.001):
            raise ValueError('Lid cavity differs from the inspected R3-LIFT source')
        repairs.append({'id': part_id, 'operation': 'fill_inaccessible_internal_cavity',
                        'bounds_mm': bounds.tolist(),
                        'added_volume_mm3': -float(cavities[0].volume()),
                        'exterior_and_open_mounting_holes': 'unchanged'})
        united = positive[0]
        components = united.decompose()
    if len(components) != 1:
        detail = [{'volume_mm3': c.volume(), 'bounds': mesh_from_solid(c).bounds.tolist()}
                  for c in components]
        raise ValueError(f'{part_id}: {len(components)} separate solids: {detail}')
    assembly_mesh = mesh_from_solid(united)
    oriented, transform = print_orientation(assembly_mesh, keep_upright=(part_id == 'P01'))
    filename = f'{part_id}_{stem}.stl'
    path = STL / filename
    oriented.export(path, file_type='stl')
    delivered = trimesh.load_mesh(path, process=True)
    if (not delivered.is_watertight or not delivered.is_winding_consistent
            or delivered.volume <= 0 or len(delivered.split(only_watertight=False)) != 1):
        raise ValueError(f'{filename}: delivered STL does not contain exactly one closed solid')
    if abs(float(delivered.bounds[0, 2])) > 1e-5 or np.any(delivered.bounds[0] < -1e-5):
        raise ValueError(f'{filename}: not grounded at the print origin')
    restore = delivered.copy()
    restore.apply_transform(np.linalg.inv(transform))
    restored_solid = solid(restore, filename + ' reconstructed')
    missing_volume = float((united - restored_solid).volume())
    extra_volume = float((restored_solid - united).volume())
    tolerance = max(.05, united.volume() * 1e-5)
    if missing_volume > tolerance or extra_volume > tolerance:
        raise ValueError(f'{filename}: source reconstruction differs by {missing_volume}, {extra_volume} mm3')
    union_checks.append({'id': part_id, 'source_objects': names,
                         'source_union_volume_mm3': original_volume,
                         'prepared_volume_mm3': float(united.volume()),
                         'intentional_internal_fill_mm3': float((united - original_union).volume()),
                         'stl_reconstruction_missing_mm3': missing_volume,
                         'stl_reconstruction_extra_mm3': extra_volume,
                         'tolerance_mm3': tolerance, 'connected_solids': len(components)})
    row = {'id': part_id, 'file': filename, 'name_ko': title, 'quantity': 1,
           'sources': names, 'dimensions_mm': np.round(delivered.extents, 4).tolist(),
           'assembly_bounds_mm': np.round(assembly_mesh.bounds, 4).tolist(),
           'volume_mm3': round(float(delivered.volume), 3),
           'watertight': True, 'winding_consistent': True, 'connected_solids': 1,
           'bed_contact_z_mm': float(delivered.bounds[0, 2]),
           'split': False, 'scale': 1.0, 'sha256': sha(path),
           'material_candidate': 'PETG / ASA; 업체 공정과 재료로 최종 확인',
           'print_to_assembly_mm': np.linalg.inv(transform).tolist()}
    rows.append(row)
    meshes.append((delivered, row))
    print('STL_VALIDATED', part_id, row['dimensions_mm'], flush=True)

# A successful generation must leave exactly the declared printable files.
if {p.name for p in STL.glob('*.stl')} != {row['file'] for row in rows}:
    raise ValueError('STL_print contains undeclared files; review before packaging')

bpy.ops.wm.read_factory_settings(use_empty=True)
closed = bpy.context.scene
closed.name = 'PRINTED_PARTS_CLOSED'
opened = bpy.data.scenes.new('PRINTED_PARTS_OPEN')
layout = bpy.data.scenes.new('INDIVIDUAL_PARTS_FULL_SIZE')
for sc in (closed, opened, layout):
    sc.unit_settings.system = 'METRIC'
    sc.unit_settings.scale_length = .001
    sc['units'] = 'mm; STL import scale 100 percent'
    sc['print_files'] = 'STL_print/P01..P04 only; each is quantity one'
    sc['source_blend_sha256'] = source_hash
    sc['electronics_and_hardware_present'] = False
    sc['physical_print_tested'] = False
palette = [(.19, .40, .49, 1), (.9, .48, .16, 1), (.40, .59, .65, 1), (.33, .62, .59, 1)]
for index, (mesh, row) in enumerate(meshes):
    data = bpy.data.meshes.new(row['id'])
    data.from_pydata(mesh.vertices.tolist(), [], mesh.faces.tolist())
    data.update()
    mat = bpy.data.materials.new(row['id'] + '_polymer')
    mat.diffuse_color = palette[index]
    mat.use_nodes = True
    mat.node_tree.nodes['Principled BSDF'].inputs['Base Color'].default_value = palette[index]
    mat.node_tree.nodes['Principled BSDF'].inputs['Roughness'].default_value = .6
    data.materials.append(mat)
    for sc in (closed, opened, layout):
        obj = bpy.data.objects.new(row['id'] + '_' + Path(row['file']).stem, data)
        sc.collection.objects.link(obj)
        obj['print_id'], obj['stl_file'], obj['quantity'] = row['id'], row['file'], 1
        obj['kind'] = 'print'
        obj['source_objects'] = row['sources']
        if sc == layout:
            obj.location = ((index % 2) * 380, (index // 2) * 360, 0)
        else:
            obj.matrix_world = Matrix(row['print_to_assembly_mm'])
            if sc == opened and row['id'] == 'P02':
                obj.matrix_world = lid_delta_up @ obj.matrix_world
    curve = bpy.data.curves.new(row['id'] + '_label', 'FONT')
    curve.body = row['id'] + '  ' + ' x '.join(f'{d:g}' for d in row['dimensions_mm']) + ' mm'
    curve.size = 12
    label = bpy.data.objects.new(row['id'] + '_label', curve)
    layout.collection.objects.link(label)
    label.location = ((index % 2) * 380, (index // 2) * 360 - 22, 0)
    label['kind'] = 'annotation'
bpy.context.window.scene = opened
for screen in bpy.data.screens:
    for area in screen.areas:
        if area.type == 'VIEW_3D':
            space = area.spaces.active
            space.clip_end = 10000
            space.shading.color_type = 'MATERIAL'
            space.region_3d.view_distance = 620
            space.region_3d.view_location = (127, 162, 120)
bpy.ops.wm.save_as_mainfile(filepath=str(OUT / 'r3_lift_printed_parts_only.blend'), compress=True)

report = {'pass': True, 'source': SOURCE.name, 'source_sha256': source_hash,
          'software': {'blender': bpy.app.version_string, 'trimesh': trimesh.__version__,
                       'manifold3d': '3.2.1'},
          'unit': 'mm', 'scale': 1, 'split_for_printer_bed': False,
          'stl_file_count': len(rows), 'quantity_total': sum(r['quantity'] for r in rows),
          'source_object_count': len(PRINT_NAMES), 'parts': rows,
          'source_inventory_checks': source_checks, 'reconstruction_checks': union_checks,
          'print_preparation_repairs': repairs,
          'removed_from_mechanical_reference': removed,
          'non_printed_objects': excluded,
          'physical_print_tested': False, 'slicer_tested': False,
          'scope': 'Delivered STL topology, connected solid, units, origin and unchanged source-union geometry. '
                   'No physical fit, material strength, load-cell precision or motor operation qualification.'}
(OUT / 'print_manifest.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
with (OUT / 'PRINT_LIST.csv').open('w', newline='', encoding='utf-8-sig') as handle:
    writer = csv.writer(handle, lineterminator='\n')
    writer.writerow(['ID', 'STL', '부품명', '수량', 'X_mm', 'Y_mm', 'Z_mm', '체적_cm3', '재료_후보', '비고'])
    for row in rows:
        writer.writerow([row['id'], row['file'], row['name_ko'], row['quantity'],
                         *row['dimensions_mm'], round(row['volume_mm3'] / 1000, 3),
                         row['material_candidate'], '원형 크기; 분할·축소 없음; 치수 변경 전 협의'])
with (OUT / 'NON_PRINTED_PARTS.csv').open('w', newline='', encoding='utf-8-sig') as handle:
    writer = csv.DictWriter(handle, fieldnames=['object', 'category', 'note', 'kind'], lineterminator='\n')
    writer.writeheader()
    writer.writerows(excluded)
if sha(SOURCE) != source_hash:
    raise ValueError('Original R3-LIFT Blender file changed')
print('SUPPLIER_PRINT_PREPARATION_COMPLETE', len(rows), 'STL files from', len(PRINT_NAMES), 'source objects', flush=True)
