"""R3-LIFT with two motor-driven articulated shutters stored INSIDE its sides.

Blender 4.5.3; numpy, trimesh, manifold3d and networkx. Outputs real mm STL,
an animated mechanical reference and a separate print-only Blender scene.
"""
import csv
import hashlib
import itertools
import json
import math
import sys
from pathlib import Path

import bpy
import manifold3d as md
import numpy as np
import trimesh
from mathutils import Matrix, Vector

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))
import kinematics as K
from profile_drive import profile as drive_profile
SOURCE = ROOT.parent / 'smart_lock_box_r3_lift/smart_lock_box_r3_lift.blend'
OUT = ROOT / 'print_ready'
for directory in (OUT / 'STL_print', ROOT / 'validation', ROOT / 'preview'):
    directory.mkdir(parents=True, exist_ok=True)


def box(lo, hi):
    return md.Manifold.cube(tuple(b-a for a, b in zip(lo, hi))).translate(lo)


def cylinder(p, radius, length, axis='Y', vertices=64):
    value = md.Manifold.cylinder(length, radius, radius, vertices)
    if axis == 'Y':
        value = value.rotate((-90, 0, 0))
    elif axis == 'X':
        value = value.rotate((0, 90, 0))
    return value.translate(p)


def mesh_of(solid):
    data = solid.as_original().simplify(1e-5).to_mesh()
    mesh = trimesh.Trimesh(np.asarray(data.vert_properties)[:, :3],
                           np.asarray(data.tri_verts), process=True)
    mesh.merge_vertices(digits_vertex=5)
    mesh.update_faces(mesh.nondegenerate_faces(height=1e-7))
    mesh.update_faces(mesh.unique_faces())
    mesh.remove_unreferenced_vertices()
    return mesh


def evaluated_mesh(obj):
    evaluated = obj.evaluated_get(bpy.context.evaluated_depsgraph_get())
    data = evaluated.to_mesh()
    try:
        data.calc_loop_triangles()
        return trimesh.Trimesh([evaluated.matrix_world @ v.co for v in data.vertices],
                               [tuple(t.vertices) for t in data.loop_triangles], process=True)
    finally:
        evaluated.to_mesh_clear()


def manifold(mesh):
    mesh.merge_vertices(digits_vertex=5)
    if not mesh.is_watertight or not mesh.is_winding_consistent or mesh.volume <= 0:
        raise ValueError('Invalid source solid')
    result = md.Manifold(md.Mesh(np.asarray(mesh.vertices, dtype=np.float32),
                                 np.asarray(mesh.faces, dtype=np.uint32)))
    assert result.status() == md.Error.NoError
    return result


def track_band(radius, y0, y1):
    """Union of a straight top, two quarter bends, and vertical side pockets."""
    band = box((K.CORNER_LEFT, y0, K.TOP-radius),
               (K.CORNER_RIGHT, y1, K.TOP+radius))
    for side, cx in [('left', K.CORNER_LEFT), ('right', K.CORNER_RIGHT)]:
        ring = cylinder((cx, y0, K.CENTRE_Z), K.RADIUS+radius, y1-y0, vertices=192)
        ring -= cylinder((cx, y0-1, K.CENTRE_Z), K.RADIUS-radius, y1-y0+2, vertices=192)
        if side == 'left':
            ring ^= box((cx-K.RADIUS-radius-1, y0-1, K.CENTRE_Z), (cx, y1+1, K.TOP+radius+1))
            x = cx-K.RADIUS
        else:
            ring ^= box((cx, y0-1, K.CENTRE_Z), (cx+K.RADIUS+radius+1, y1+1, K.TOP+radius+1))
            x = cx+K.RADIUS
        band += ring + box((x-radius, y0, 8), (x+radius, y1, K.CENTRE_Z))
    return band


def orient(mesh, upright=False):
    choices = []
    for perm in itertools.permutations(range(3)):
        for signs in itertools.product((-1, 1), repeat=3):
            rotation = np.eye(3)[list(perm)] * np.array(signs)[:, None]
            if np.linalg.det(rotation) < .9 or (upright and not np.allclose(rotation[2], [0, 0, 1])):
                continue
            vertices = mesh.vertices @ rotation.T
            low, high = vertices.min(axis=0), vertices.max(axis=0)
            bottom = np.all(abs(vertices[mesh.faces, 2]-low[2]) < .001, axis=1)
            choices.append(((round(float(high[2]-low[2]), 4), -float(mesh.area_faces[bottom].sum())), rotation, low))
    _, rotation, low = min(choices, key=lambda item: item[0])
    transform = np.eye(4)
    transform[:3, :3], transform[:3, 3] = rotation, -low
    result = mesh.copy()
    result.apply_transform(transform)
    return result, transform


bpy.ops.wm.open_mainfile(filepath=str(SOURCE))
bpy.context.preferences.filepaths.save_version = 0
scene = bpy.context.scene
scene.name = 'R3_LIFT_INTERNAL_DUAL_SHUTTERS'
scene.frame_set(1)
bpy.context.view_layer.update()
source_sha = hashlib.sha256(SOURCE.read_bytes()).hexdigest()
support_names = [f'L_deck_post_{x}_{y}' for x in (37, 224) for y in (185, 300)]
support_names += [f'L_limit_switch_{part}_{x}' for x in (58, 210) for part in ('backplate', 'foot')]
support_names += ['L_switch_mount_panel', 'L_switch_mount_deck']
reuse_names = ['R3_base_255x324', 'L_front_wall', 'L_rear_wall', 'L_captive_service_panel',
               'L_panel_internal_ear_29', 'L_panel_internal_ear_229', 'L_fixed_guard_deck', *support_names]
originals = {name: manifold(evaluated_mesh(scene.objects[name])) for name in reuse_names}
deleted = []
case_names = {'R3_right_wall', '셸_격납슬롯내벽', 'L_right_lower_extension', 'L_right_top_seal',
              'L_left_outer_wall', 'L_slot_inner_extension', 'L_guide_lower_support_6',
              'L_guide_lower_support_312', *reuse_names}
for obj in list(scene.objects):
    old_door = (obj.name.startswith(('도어_', '잠금_', 'R3_keeper_', 'L_lock_pedestal_',
                                    'L_switch_mount_latch_', 'L_switch_mount_closed', 'L_switch_mount_stowed'))
                or obj.name in {'R3_lock_base', 'R3_lock_bolt_4p3mm', 'R3_door_keeper', 'RIG_도어_Y축회전_하강'})
    electronics = any(c.name == 'L06_ELECTRONICS' for c in obj.users_collection)
    if obj.name in case_names or old_door or electronics or obj.get('kind') in ('reference', 'annotation', 'wire_route') or obj.type == 'FONT':
        deleted.append(obj.name)
        bpy.data.objects.remove(obj, do_unlink=True)

PRINT = bpy.data.collections.new('PRINTABLE_PARTS')
scene.collection.children.link(PRINT)
HARDWARE = bpy.data.collections.new('PURCHASED_DO_NOT_PRINT')
scene.collection.children.link(HARDWARE)
colors = {'body': (.17, .36, .45, 1), 'shutter': (.87, .46, .15, 1),
          'rail': (.32, .53, .59, 1), 'gear': (.86, .26, .07, 1), 'metal': (.39, .43, .48, 1)}
materials = {}
for name, color in colors.items():
    mat = bpy.data.materials.new('S_'+name)
    mat.diffuse_color = color
    mat.use_nodes = True
    bsdf = mat.node_tree.nodes['Principled BSDF']
    bsdf.inputs['Base Color'].default_value = color
    bsdf.inputs['Roughness'].default_value = .55
    materials[name] = mat


def object_from_mesh(name, mesh, color, printable=True):
    data = bpy.data.meshes.new(name)
    data.from_pydata(mesh.vertices.tolist(), [], mesh.faces.tolist())
    data.update()
    data.materials.append(materials[color])
    obj = bpy.data.objects.new(name, data)
    (PRINT if printable else HARDWARE).objects.link(obj)
    obj['kind'] = 'print' if printable else 'purchased_envelope'
    return obj


rows, assets, instances = [], {}, {}


def asset(part_id, name, title, shape, quantity, color='rail', upright=False):
    mesh = mesh_of(shape)
    if len(mesh.split(only_watertight=False)) != 1 or not mesh.is_watertight or not mesh.is_winding_consistent or mesh.volume <= 0:
        raise ValueError(f'{part_id} {name}: not a single closed solid')
    printed, transform = orient(mesh, upright)
    filename = part_id+'_'+name+'.stl'
    path = OUT / 'STL_print' / filename
    printed.export(path, file_type='stl')
    delivered = trimesh.load_mesh(path, process=True)
    assert delivered.is_watertight and delivered.is_winding_consistent and delivered.volume > 0
    assert len(delivered.split(only_watertight=False)) == 1
    assert np.allclose(delivered.bounds[0], [0, 0, 0], atol=1e-5)
    obj = object_from_mesh(part_id+'_'+name+'_template', mesh, color)
    obj['print_id'] = part_id
    assets[part_id] = obj
    instances[part_id] = []
    rows.append({'id': part_id, 'file': filename, 'name_ko': title, 'quantity': quantity,
                 'dimensions_mm': np.round(delivered.extents, 4).tolist(),
                 'volume_mm3': round(float(delivered.volume), 3),
                 'watertight': True, 'connected_solids': 1, 'bed_contact_z_mm': 0,
                 'sha256': hashlib.sha256(path.read_bytes()).hexdigest(),
                 'print_to_local_mm': np.linalg.inv(transform).tolist()})
    print('EXPORTED', part_id, quantity, rows[-1]['dimensions_mm'], flush=True)
    return obj


def place(part_id, name, transform=None):
    template = assets[part_id]
    obj = bpy.data.objects.new(name, template.data)
    PRINT.objects.link(obj)
    obj['kind'], obj['print_id'] = 'print', part_id
    if transform is not None:
        obj.matrix_world = Matrix(transform)
    instances[part_id].append(obj)
    return obj


# Rebuild the walls around the unchanged R3 lift, preserving its mounting base.
body = originals['R3_base_255x324'] + originals['L_front_wall'] + originals['L_rear_wall']
for name in support_names:
    body += originals[name]
body += box((0, 6, 6), (4, 318, K.HEIGHT))
body += box((253, 6, 6), (255, 318, K.HEIGHT))
body += box((18, 11, 6), (21, 313, 147))
body += box((242, 11, 6), (245, 313, 147))
for y0, y1 in ((0, 6), (315, 324)):
    body += box((0, y0, 108), (255, y1, K.HEIGHT))
    body += box((5, y0, 6), (22, y1, 108))
    body += box((241, y0, 6), (255, y1, 108))
# Covers over the side pockets, with sufficient clearance above the slat tops.
body += box((0, 9, 168), (24, 315, K.HEIGHT))
body += box((237.5, 9, 168), (255, 315, K.HEIGHT))
body -= track_band(2.1, 2, 6.01)
body -= track_band(2.1, 314.99, 319)
# The front drive wheels replace the inner wall of the bend. The outer channel
# still retains the hinge rollers; the rear bend remains an ordinary guide.
for cx in (K.CORNER_LEFT, K.CORNER_RIGHT):
    body -= cylinder((cx, -.1, K.CENTRE_Z), K.RADIUS+1.3, 6.2, vertices=128)
    body -= cylinder((cx, -.1, K.CENTRE_Z), 17.2, 1.7, vertices=128)
    for angle in (30, 150, 210, 330):
        a = math.radians(angle)
        body -= cylinder((cx+15*math.cos(a), 1.4, K.CENTRE_Z+15*math.sin(a)), .8, 4.8)

bolt_points = [(20, 20), (20, 75), (20, 115), (243, 20), (243, 75), (243, 115),
               (50, 147), (95, 147), (145, 147), (195, 147), (226, 147)]
for x, z in bolt_points:
    body -= cylinder((x, 1, z), .8, 6)
    body -= cylinder((x, 314, z), .8, 7)
asset('P01', 'internal_storage_case', '내부 수납형 케이스', body, 1, 'body', True)
place('P01', 'S_CASE')

panel = originals['L_captive_service_panel'] + originals['L_panel_internal_ear_29'] + originals['L_panel_internal_ear_229']
asset('P02', 'service_panel', '전면 정비 패널', panel, 1)
place('P02', 'S_SERVICE_PANEL')
asset('P03', 'guard_deck', 'R3 고정 보호판', originals['L_fixed_guard_deck'], 1)
place('P03', 'S_GUARD_DECK')


def retainer(y0, y1, front):
    part = box((0, y0, 108), (255, y1, K.HEIGHT))
    part += box((5, y0, 6), (22, y1, 108)) + box((241, y0, 6), (255, y1, 108))
    part -= track_band(1.0, y0-.1, y1+.1)
    for x, z in bolt_points:
        part -= cylinder((x, y0-1, z), 1.2, y1-y0+2)
    if front:
        for cx in (K.CORNER_LEFT, K.CORNER_RIGHT):
            part -= cylinder((cx, y0-1, K.CENTRE_Z), 2.15, 5)
            # Manufacturer front-face M1.6 holes, 9 mm apart. Heads recess
            # completely into the plate and do not touch the drive wheel.
            for dx in (-4.5, 4.5):
                part -= cylinder((cx+dx, y0-.1, K.CENTRE_Z), .9, 3.2)
                part -= cylinder((cx+dx, y0-.1, K.CENTRE_Z), 1.65, 1.3)
    return part


asset('P04', 'front_track_retainer', '앞 가이드·모터 고정판', retainer(6, 9, True), 1)
place('P04', 'S_FRONT_RETAINER')
asset('P05', 'rear_track_retainer', '뒤 가이드 고정판', retainer(313, 315, False), 1)
place('P05', 'S_REAR_RETAINER')


def slat(leading=False):
    # Alternating knuckles interleave across the 301 mm span. The 0.6 mm axial
    # spaces are assembly clearances; hinge holes accept separate steel pins.
    value = box((.25, 11.5, 1.6), (K.PITCH-.25, 312.5, 3.4))
    edges = [(0, 0), (K.PITCH, 1)]
    span, cells = 301., 18
    for x, parity in edges:
        for j in range(cells):
            if j % 2 != parity:
                continue
            y0 = 11.5+j*span/cells+.3
            y1 = 11.5+(j+1)*span/cells-.3
            ring = cylinder((x, y0, 0), 1.9, y1-y0, vertices=32)
            ring -= cylinder((x, y0-.1, 0), .75, y1-y0+.2, vertices=32)
            value += ring
    if leading:
        value += box((-2.1, 11.5, 1.6), (.5, 312.5, 3.4))
    # Relieve the roof around the mating link's knuckles. Axial interleaving
    # alone is insufficient: an unrelieved roof would hit the neighbouring
    # ring above the pin. Keep 0.25 mm radial clearance through the bend.
    for x, parity in edges:
        for j in range(cells):
            if j % 2 == parity:
                continue
            y0 = 11.5+j*span/cells-.05
            y1 = 11.5+(j+1)*span/cells+.05
            value -= cylinder((x, y0, 0), 2.15, y1-y0, vertices=48)
    return value


asset('P06', 'hinged_slat', '분절 덮개 슬랫', slat(), 42, 'shutter')
asset('P07', 'leading_slat', '중앙 맞댐 선단 슬랫', slat(True), 2, 'shutter')
roller = cylinder((0, 0, 0), 1.7, 3.5, vertices=48) - cylinder((0, -.1, 0), .75, 3.7, vertices=48)
asset('P08', 'guide_roller', '힌지 끝 가이드 롤러', roller, 92, 'rail')
sprocket = drive_profile()
sprocket += cylinder((0, 1.8, 0), 4.5, 1)
d_bore = cylinder((0, 1.3, 0), 1.55, 5, vertices=64) ^ box((-2, 1.2, -2), (1.03, 6.5, 2))
sprocket -= d_bore
asset('P09', 'drive_sprocket', '12톱니 모터 구동 휠', sprocket, 2, 'gear')

cover = cylinder((0, 0, 0), 17, 1.5, vertices=128) - cylinder((0, -.1, 0), 1.8, 1.7)
for angle in (30, 150, 210, 330):
    a = math.radians(angle)
    cover -= cylinder((15*math.cos(a), -.1, 15*math.sin(a)), 1.2, 1.7)
asset('P10', 'drive_wheel_cover', '구동 휠 보호·이탈 방지 덮개', cover, 2, 'rail')

shutters, motors, sprockets, hinge_objects = {}, [], {}, {}
pin_mesh = mesh_of(cylinder((0, 2.5, 0), .6, 316, vertices=24))
for side, cx in (('left', K.CORNER_LEFT), ('right', K.CORNER_RIGHT)):
    shutters[side] = [place('P07' if i == 0 else 'P06', f'S_{side.upper()}_SLAT_{i:02d}') for i in range(K.SLATS)]
    hinge_objects[side] = []
    for index in range(K.SLATS+1):
        pin = object_from_mesh(f'S_{side}_STEEL_PIN_{index:02d}', pin_mesh, 'metal', False)
        pin['part'] = '1.2 mm stainless pin, 316 mm long; retain ends after assembly'
        wheels = [place('P08', f'S_{side}_{end}_ROLLER_{index:02d}') for end in ('front', 'rear')]
        hinge_objects[side].append((pin, wheels))
    gear = place('P09', f'S_{side}_DRIVE_WHEEL')
    gear.location = (cx, 0, K.CENTRE_Z)
    sprockets[side] = gear
    transform = np.eye(4)
    transform[:3, 3] = [cx, 0, K.CENTRE_Z]
    place('P10', f'S_{side}_DRIVE_COVER', transform)
    motor_shape = box((cx-6, 9, K.CENTRE_Z-5), (cx+6, 38.1, K.CENTRE_Z+5))
    motor = object_from_mesh('S_'+side+'_MOTOR_POLOLU_3046', mesh_of(motor_shape), 'metal', False)
    motor['part'] = 'Pololu 3046, 1000:1 HPCB 12 V; conservative 29.1 mm body length from Rev 6.2 drawing'
    motors.append(motor)
    shaft = cylinder((0, 0, 0), 1.5, 9, vertices=48)
    shaft ^= box((-2, -1, -2), (1, 10, 2))
    shaft_obj = object_from_mesh('S_'+side+'_MOTOR_D_SHAFT', mesh_of(shaft), 'metal', False)
    shaft_obj.parent = gear

# Animate all hinged links from evaluated, fixed-pitch geometry. New lid motion
# finishes before the original R3 floor starts rising at frame 72.
previous_phase = {}
motion_rows = []
for frame in range(1, 241):
    progress = K.travel_at(frame)
    for side in ('left', 'right'):
        points, distances = K.hinges(progress, side)
        for index, obj in enumerate(shutters[side]):
            obj.matrix_world = Matrix(K.slat_matrix(points[index], points[index+1], side))
            obj.keyframe_insert('location', frame=frame)
            obj.keyframe_insert('rotation_euler', frame=frame)
        for (point, (pin, wheels)) in zip(points, hinge_objects[side]):
            pin.location = (point[0], 0, point[1])
            pin.keyframe_insert('location', frame=frame)
            for wheel, y in zip(wheels, (2.25, 315.25)):
                wheel.location = (point[0], y, point[1])
                wheel.keyframe_insert('location', frame=frame)
        angle = K.phase(points, distances, side)
        step = 2*math.pi/K.TEETH
        if side in previous_phase:
            angle += round((previous_phase[side]-angle)/step)*step
        previous_phase[side] = angle
        sprockets[side].rotation_euler.y = angle
        sprockets[side].keyframe_insert('rotation_euler', frame=frame)
        if frame in (1, 44, 72, 108, 168, 192, 216, 240):
            motion_rows.append({'frame': frame, 'side': side, 'feed_mm': progress,
                                'hinge_centres_xz': points.tolist(), 'sprocket_angle_rad': angle})

for template in assets.values():
    bpy.data.objects.remove(template, do_unlink=True)
for row in rows:
    assert len(instances[row['id']]) == row['quantity'], row['id']
for action in bpy.data.actions:
    for layer in action.layers:
        for strip in layer.strips:
            for bag in getattr(strip, 'channelbags', []):
                for curve in bag.fcurves:
                    for key in curve.keyframe_points:
                        key.interpolation = 'LINEAR'
scene.unit_settings.system, scene.unit_settings.scale_length = 'METRIC', .001
scene.frame_start, scene.frame_end, scene.render.fps = 1, 240, 12
scene.timeline_markers.clear()
for frame, text in [(1, 'BOTH CLOSED'), (44, 'OPENING INTO SIDE POCKETS'), (72, 'BOTH STORED INSIDE'),
                    (108, 'R3 FLOOR UP 27 mm'), (168, 'FLOOR DOWN'), (192, 'START CLOSE'), (240, 'BOTH CLOSED')]:
    scene.timeline_markers.new(text, frame=frame)
scene['description'] = 'Two opposed internally-stored articulated shutters; two added gearmotors; original R3 27 mm lift'
scene['units'] = 'mm'
scene['physical_tested'] = False
scene.frame_set(108)
bpy.context.view_layer.update()
for screen in bpy.data.screens:
    for area in screen.areas:
        if area.type == 'VIEW_3D':
            area.spaces.active.clip_end = 10000
            area.spaces.active.region_3d.view_distance = 600
            area.spaces.active.region_3d.view_location = (127, 162, 90)
            area.spaces.active.shading.color_type = 'MATERIAL'
bpy.ops.wm.save_as_mainfile(filepath=str(ROOT / 'r3_lift_dual_internal_slide.blend'), compress=True)

# The print-only copy excludes all inherited metal hardware and all motors.
for obj in list(scene.objects):
    if obj.type in ('MESH', 'CURVE', 'FONT') and obj not in PRINT.objects.values():
        bpy.data.objects.remove(obj, do_unlink=True)
scene['description'] = 'Only printable enclosure/shutters and their existing animation. Print individual STL using quantities.'
bpy.ops.wm.save_as_mainfile(filepath=str(OUT / 'printed_parts_only.blend'), compress=True)

report = {'revision': 'R3-LIFT-DUAL-INTERNAL-SLIDE', 'source_sha256': source_sha,
          'outside_mm': [255, 324, K.HEIGHT], 'shutter_count': 2, 'new_motor_count': 2,
          'total_motor_count_including_existing_lift': 3,
          'motor_model': 'Pololu 3046 1000:1 HPCB 12 V',
          'motor_sources': ['https://www.pololu.com/product/3046/specs', 'https://www.pololu.com/file/0J1487/pololu-micro-metal-gearmotors.pdf'],
          'slat_pitch_mm': K.PITCH, 'slats_per_shutter': K.SLATS, 'roller_pitch_radius_mm': K.RADIUS,
          'sprocket_teeth': K.TEETH, 'nominal_guide_feed_mm': K.TRAVEL,
          'original_lift_mm': 27, 'unit': 'mm', 'parts': rows, 'motion_samples': motion_rows,
          'removed_original_objects': deleted, 'physical_print_tested': False, 'powered_motion_tested': False}
(OUT / 'print_manifest.json').write_text(json.dumps(report, ensure_ascii=False, indent=2)+'\n', encoding='utf-8')
with (OUT / 'PRINT_LIST.csv').open('w', newline='', encoding='utf-8-sig') as handle:
    writer = csv.writer(handle)
    writer.writerow(['ID', 'STL', '부품명', '수량', 'X_mm', 'Y_mm', 'Z_mm', '체적_cm3'])
    for row in rows:
        writer.writerow([row['id'], row['file'], row['name_ko'], row['quantity'], *row['dimensions_mm'], row['volume_mm3']/1000])
assert hashlib.sha256(SOURCE.read_bytes()).hexdigest() == source_sha
print('BUILD_COMPLETE', len(rows), 'STL types', sum(r['quantity'] for r in rows), 'printed pieces', flush=True)
