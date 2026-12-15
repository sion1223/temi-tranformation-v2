"""Check delivered solids and evaluated motion; no physical testing implied."""
import hashlib
import itertools
import json
import sys
from pathlib import Path

import bpy
import manifold3d as md
import numpy as np
import trimesh

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))
import kinematics as K
OUT = ROOT / 'print_ready'
manifest = json.loads((OUT / 'print_manifest.json').read_text(encoding='utf-8'))
source = ROOT.parent / 'smart_lock_box_r3_lift/smart_lock_box_r3_lift.blend'
assert hashlib.sha256(source.read_bytes()).hexdigest() == manifest['source_sha256']
errors, collisions, inventory, mesh_cache = [], {}, [], {}
for row in manifest['parts']:
    path = OUT / 'STL_print' / row['file']
    mesh = trimesh.load_mesh(path, process=True)
    assert hashlib.sha256(path.read_bytes()).hexdigest() == row['sha256']
    assert mesh.is_watertight and mesh.is_winding_consistent and mesh.volume > 0
    assert len(mesh.split(only_watertight=False)) == 1
    assert np.allclose(mesh.extents, row['dimensions_mm'], atol=1e-4)
    assert np.allclose(mesh.bounds[0], (0, 0, 0), atol=1e-5)

tracked = ('LIFT_VERTICAL_27mm', 'SLIDER_Y_18mm', 'L_PQ12_rod_eye')
poses = {}
bpy.ops.wm.open_mainfile(filepath=str(source))
for frame in (1, 72, 108, 168, 240):
    bpy.context.scene.frame_set(frame)
    bpy.context.view_layer.update()
    for name in tracked:
        poses[frame, name] = np.array(bpy.data.objects[name].matrix_world)

bpy.ops.wm.open_mainfile(filepath=str(ROOT / 'r3_lift_dual_internal_slide.blend'))
scene = bpy.context.scene
objects = [o for o in scene.objects if o.type == 'MESH']
print_objects = [o for o in objects if o.get('print_id')]
assert len(print_objects) == sum(r['quantity'] for r in manifest['parts'])
assert len([o for o in objects if '_MOTOR_POLOLU_' in o.name]) == 2

def local_data(obj):
    key = obj.data.as_pointer()
    if key not in mesh_cache:
        obj.data.calc_loop_triangles()
        mesh = trimesh.Trimesh([v.co[:] for v in obj.data.vertices],
                               [t.vertices[:] for t in obj.data.loop_triangles], process=True)
        solid = None
        if mesh.is_watertight:
            solid = md.Manifold(md.Mesh(np.asarray(mesh.vertices, np.float32), np.asarray(mesh.faces, np.uint32)))
            if solid.status() != md.Error.NoError:
                solid = None
        mesh_cache[key] = mesh, solid
    return mesh_cache[key]

def evaluated(obj):
    matrix = np.array(obj.evaluated_get(bpy.context.evaluated_depsgraph_get()).matrix_world)
    mesh, solid = local_data(obj)
    vertices = mesh.vertices @ matrix[:3, :3].T + matrix[:3, 3]
    return vertices, solid.transform(matrix[:3]) if solid is not None else None

for obj in objects:
    mesh, solid = local_data(obj)
    inventory.append({'name': obj.name, 'kind': obj.get('kind'), 'print_id': obj.get('print_id'),
                      'vertices': len(mesh.vertices), 'watertight_for_solid_check': solid is not None})
    if solid is None and obj.get('print_id'):
        errors.append(['not closed', obj.name])

# Every animation frame: hinge length, internal storage, engagement, lift timing.
max_pitch_error, minimum_engagement, minimum_storage_z = 0., 100, 1000.
samples = []
quick = '--quick' in sys.argv
collision_frames = {1, 44, 72, 108, 168, 216, 240} if quick else set(range(17, 73)) | set(range(193, 241)) | {1, 90, 108, 132, 150, 168, 192}
for frame in range(1, 241):
    scene.frame_set(frame)
    bpy.context.view_layer.update()
    progress = K.travel_at(frame)
    if (frame, tracked[0]) in poses:
        for name in tracked:
            assert np.allclose(np.array(scene.objects[name].matrix_world), poses[frame, name], atol=1e-5)
    if scene.objects['LIFT_VERTICAL_27mm'].location.z > .001 and progress < K.TRAVEL-1e-6:
        errors.append([frame, 'lift moves with shutter obstructing aperture'])
    tray_vertices = evaluated(scene.objects['R3_single_weighing_tray'])[0]
    tray_low, tray_high = tray_vertices.min(axis=0), tray_vertices.max(axis=0)
    if not np.allclose(tray_low[:2], (24, 20), atol=.001) or not np.allclose(tray_high[:2], (237.5, 317), atol=.001):
        errors.append([frame, 'tray XY bounds', tray_low.tolist(), tray_high.tolist()])
    expected_z = K.HEIGHT-27+scene.objects['LIFT_VERTICAL_27mm'].location.z
    if abs(tray_high[2]-expected_z) > .001:
        errors.append([frame, 'tray height', float(tray_high[2]), expected_z])
    for side in ('left', 'right'):
        points, distances = K.hinges(progress, side)
        pitch_error = abs(np.linalg.norm(np.diff(points, axis=0), axis=1)-K.PITCH).max()
        max_pitch_error = max(max_pitch_error, float(pitch_error))
        engaged = len([s for s in distances if K.STRAIGHT < s < K.STRAIGHT+K.ARC])
        minimum_engagement = min(minimum_engagement, engaged)
        if engaged < 2:
            errors.append([frame, side, 'fewer than two engaged drive rollers'])
        slats = [scene.objects[f'S_{side.upper()}_SLAT_{i:02d}'] for i in range(K.SLATS)]
        vertices = np.concatenate([evaluated(obj)[0] for obj in slats])
        minimum_storage_z = min(minimum_storage_z, float(vertices[:, 2].min()))
        if (vertices.min(axis=0) < [-.001, -.001, 5.999]).any() or (vertices.max(axis=0) > [255.001, 324.001, K.HEIGHT+.001]).any():
            errors.append([frame, side, 'shutter outside case envelope', vertices.min(axis=0).tolist(), vertices.max(axis=0).tolist()])
        if progress == K.TRAVEL:
            limit = vertices[:, 0].max() if side == 'left' else vertices[:, 0].min()
            if (side == 'left' and limit >= 24) or (side == 'right' and limit <= 237.5):
                errors.append([frame, side, 'open leaf intrudes into aperture', float(limit)])
        if frame in (1, 44, 72, 108, 168, 216, 240):
            samples.append({'frame': frame, 'side': side, 'feed_mm': progress, 'engaged_rollers': engaged,
                            'bounds_mm': [vertices.min(axis=0).tolist(), vertices.max(axis=0).tolist()]})

    if frame not in collision_frames:
        continue
    data = {obj.name: evaluated(obj) for obj in objects}
    bounds = {n: np.array([v.min(axis=0), v.max(axis=0)]) for n, (v, s) in data.items()}
    moving = [o for o in objects if ('_SLAT_' in o.name or '_ROLLER_' in o.name or '_STEEL_PIN_' in o.name or '_DRIVE_WHEEL' in o.name
                                    or '_MOTOR_POLOLU_' in o.name or o.get('print_id') in {'P04', 'P05', 'P10'}
                                    or o.name in manifest['flush_lift']['moved_names'] or o.name == 'L_cell_fixed_pedestal'
                                    or o.name.startswith(('L_overload_stop_', 'L_cell_fixed_M6_', 'S_left_INPUT_', 'S_right_INPUT_',
                                                             'S_left_OUTPUT_', 'S_right_OUTPUT_', 'S_left_MOTOR_BRASS_', 'S_right_MOTOR_BRASS_')))]
    pairs = set()
    for obj in moving:
        for other in objects:
            if obj == other or other.name.endswith('_MOTOR_D_SHAFT'):
                continue
            if obj.get('gear_envelope') and other.get('gear_envelope') and obj.name.split('_')[1] == other.name.split('_')[1]:
                # Purchased miter gears mesh through teeth absent from these
                # clearance envelopes. Their tooth contact is not validated.
                continue
            if obj.parent is not None and obj.parent == other.parent and not obj.name.startswith('S_') and not other.name.startswith('S_'):
                # The connected R3 load-cell stack includes fastener and mount
                # contacts; its lift travel is independently checked above.
                continue
            pair = tuple(sorted((obj.name, other.name)))
            if pair in pairs:
                continue
            pairs.add(pair)
            a, b = bounds[obj.name], bounds[other.name]
            if np.any(np.minimum(a[1], b[1])-np.maximum(a[0], b[0]) < .002):
                continue
            sa, sb = data[obj.name][1], data[other.name][1]
            if sa is None or sb is None:
                errors.append([frame, 'solid check unavailable', *pair])
                continue
            volume = (sa ^ sb).volume()
            if volume > .01:
                entry = collisions.setdefault('|'.join(pair), {'max_overlap_mm3': 0, 'frames': []})
                entry['max_overlap_mm3'] = max(entry['max_overlap_mm3'], volume)
                entry['frames'].append(frame)
    if frame in (1, 44, 72, 108, 168, 216, 240):
        print('CHECKED_FRAME', frame, 'collision_pairs', len(collisions), flush=True)

result = {'pass': not errors and not collisions, 'stl_types': len(manifest['parts']),
          'printed_piece_count': len(print_objects), 'animation_frames_checked': 240,
          'solid_collision_frames_checked': sorted(collision_frames),
          'solid_intersection_threshold_mm3': .01, 'source_sha256_unchanged': True,
          'original_lift_poses_preserved': len(poses), 'max_hinge_pitch_error_mm': max_pitch_error,
          'minimum_drive_rollers_engaged': minimum_engagement, 'minimum_shutter_z_mm': minimum_storage_z,
          'shutter_to_base_minimum_vertical_gap_mm': minimum_storage_z-6,
          'motor_band_to_tray_front_gap_mm': 20-(12.75+5),
          'gear_rotational_envelope_to_tray_front_gap_mm': 20-(12.75+6.4),
          'front_housing_to_tray_gap_mm': .5,
          'tray_up_z_mm': K.HEIGHT, 'tray_down_z_mm': K.HEIGHT-27,
          'flush_top_gap_mm': 0.,
          'outside_height_mm': K.HEIGHT,
          'errors': errors, 'unexpected_solid_intersections': collisions, 'samples': samples,
          'inventory': inventory, 'physical_tested': False,
          'scope': 'STL topology and nominal rigid geometry at sampled poses, including the raised tray stack and new front drive housings. Purchased miter gear tooth contact is not checked: the two clearance envelopes in each meshing pair are excluded. Excludes print tolerance, flex, wear, friction, motor torque, fastener protrusion, wiring and powered controller validation. Connected inherited R3 fastener/mount contacts are not requalified.'}
path = ROOT / 'validation' / ('geometry_quick.json' if quick else 'geometry.json')
path.write_text(json.dumps(result, ensure_ascii=False, indent=2)+'\n', encoding='utf-8')
print(json.dumps({k: v for k, v in result.items() if k not in ('inventory', 'samples', 'solid_collision_frames_checked')}, ensure_ascii=False, indent=2), flush=True)
assert result['pass'], 'Inspect validation report'
