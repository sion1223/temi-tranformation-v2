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
import right_angle_drive as D
import direct_lift as L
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
        band += ring + box((x-radius, y0, K.BASE+.2), (x+radius, y1, K.CENTRE_Z))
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
scene=bpy.context.scene
scene.name='R3_COMPACT_DIRECT_LIFT'
scene.frame_set(1)
bpy.context.view_layer.update()
source_sha=hashlib.sha256(SOURCE.read_bytes()).hexdigest()
original={key:manifold(evaluated_mesh(scene.objects[name])) for key,name in [('cell','R3_L6D_3kg_envelope'),('tray','R3_single_weighing_tray')]}
deleted=[o.name for o in scene.objects]
for obj in list(scene.objects):
    bpy.data.objects.remove(obj,do_unlink=True)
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
        print('BAD_SOLID', part_id, mesh.is_watertight, mesh.is_winding_consistent, [(float(c.volume), c.bounds.tolist(), len(c.faces)) for c in mesh.split(only_watertight=False)], flush=True)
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


# Two floors: enclosure base and one moving cargo tray.
body=box((0,0,0),(255,324,K.BASE))
body+=box((0,0,K.BASE),(255,6,K.HEIGHT))
body-=box((25,-.1,6),(241,6.1,56))
body+=box((0,319.5,K.BASE),(255,324,K.HEIGHT))
body+=box((0,6,K.BASE),(4,319.5,K.HEIGHT))+box((253,6,K.BASE),(255,319.5,K.HEIGHT))
body+=box((18,11,K.BASE),(21,313,K.TOP-22))+box((242,11,K.BASE),(245,313,K.TOP-22))
body+=box((0,9,K.HEIGHT-2),(23.5,319.5,K.HEIGHT))+box((238,9,K.HEIGHT-2),(255,319.5,K.HEIGHT))
body-=track_band(2.1,2,6.01)
body-=track_band(2.1,319.49,322.5)
for cx in (K.CORNER_LEFT,K.CORNER_RIGHT):
    body-=cylinder((cx,-.1,K.CENTRE_Z),K.RADIUS+1.3,6.2,vertices=128)
    body-=cylinder((cx,-.1,K.CENTRE_Z),17.2,1.7,vertices=128)
    for angle in (30,150,210,330):
        a=math.radians(angle)
        body-=cylinder((cx+15*math.cos(a),1.4,K.CENTRE_Z+15*math.sin(a)),.8,4.8)
bolt_points=[(20,20),(20,65),(20,K.CENTRE_Z-24),(243,20),(243,65),(243,K.CENTRE_Z-24),*[(x,K.TOP-16) for x in (50,95,145,195,226)]]
for x,z in bolt_points:
    body-=cylinder((x,1,z),.8,6)
    body-=cylinder((x,318.5,z),.8,4.5)
for x,z in L.top_mount_points():
    body-=cylinder((x,1,z),.8,5.1)
for x,z in L.rear_mount_points():
    body-=cylinder((x,319.4,z),.8,4.4)
for x in (29,229):
    body+=box((x-4,5.5,49),(x+4,15,58))
    body-=cylinder((x,1,51),1.2,15)
body=L.base_features(body,box,cylinder)
asset('P01','compact_case','1층 바닥 일체형 저상 케이스',body,1,'body',True)
place('P01','S_CASE')
panel=box((25.5,1,6.5),(240.5,5,55.5))
for x in (29,229):
    panel-=cylinder((x,.9,51),1.7,4.2)
panel-=cylinder((196,.9,13),2.5,4.2)
asset('P02','service_panel','1층 정비 패널',panel,1)
place('P02','S_SERVICE_PANEL')
def retainer(y0,y1,front):
    part=box((0,y0,K.HEIGHT-32),(255,y1,K.HEIGHT))
    part+=box((5,y0,K.BASE),(22,y1,K.HEIGHT-32))+box((241,y0,K.BASE),(255,y1,K.HEIGHT-32))
    part-=track_band(1.,y0-.1,y1+.1)
    for x,z in bolt_points:
        part-=cylinder((x,y0-1,z),1.2,y1-y0+2)
    if front:
        for side,cx in [('left',K.CORNER_LEFT),('right',K.CORNER_RIGHT)]:
            part+=D.housing(cx,K.CENTRE_Z,side,box,cylinder)
            part-=D.clearance(cx,K.CENTRE_Z,side,box,cylinder)
        for x,z in L.top_mount_points():
            part-=cylinder((x,y0-.1,z),1.2,y1-y0+.2)
    else:
        for x,z in L.rear_mount_points():
            part-=cylinder((x,y0-.1,z),1.2,y1-y0+.2)
        for x,z in bolt_points:
            part-=md.Manifold.cylinder(1,2.2,1.2,64).rotate((-90,0,0)).translate((x,y0,z))
    for delta in ((0,0,0),(.15,0,0),(-.15,0,0),(0,.15,0),(0,-.15,0),(0,0,.15),(0,0,-.15)):
        part-=body.translate(delta)
    return part
asset('P04','front_track_retainer','앞 덮개 가이드·모터 고정판',retainer(6,9,True),1)
place('P04','S_FRONT_RETAINER')
asset('P05','rear_track_retainer','뒤 덮개 가이드',retainer(317.5,319.5,False),1)
place('P05','S_REAR_RETAINER')
def slat(leading=False):
    # Alternating knuckles interleave across the 304 mm span. The 0.6 mm axial
    # spaces are assembly clearances; hinge holes accept separate steel pins.
    value = box((.25, 11.5, 1.6), (K.PITCH-.25, 315.5, 3.4))
    edges = [(0, 0), (K.PITCH, 1)]
    span, cells = 304., 18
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
        value += box((-2.1, 11.5, 1.6), (.5, 315.5, 3.4))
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


asset('P06', 'hinged_slat', '분절 덮개 슬랫', slat(), 2*(K.SLATS-1), 'shutter')
asset('P07', 'leading_slat', '중앙 맞댐 선단 슬랫', slat(True), 2, 'shutter')
roller = cylinder((0, 0, 0), 1.7, 2.5, vertices=48) - cylinder((0, -.1, 0), .75, 2.7, vertices=48)
asset('P08', 'guide_roller', '힌지 끝 가이드 롤러', roller, 4*(K.SLATS+1), 'rail')
sprocket = drive_profile()
sprocket -= cylinder((0, 2.1, 0), 3.55, 4)
# Two radial screw passages align with M2 tapped holes added to the brass hub.
for angle in (0, 90):
    sprocket -= cylinder((2, 4.25, 0), 1.1, 10, axis='X').rotate((0, angle, 0))
asset('P09', 'drive_sprocket', '12톱니 모터 구동 휠', sprocket, 2, 'gear')

cover = cylinder((0, 0, 0), 17, 1.5, vertices=128) - cylinder((0, -.1, 0), 2.2, 1.7)
for angle in (30, 150, 210, 330):
    a = math.radians(angle)
    cover -= cylinder((15*math.cos(a), -.1, 15*math.sin(a)), 1.2, 1.7)
asset('P10', 'drive_wheel_cover', '구동 휠 보호·이탈 방지 덮개', cover, 2, 'rail')

shutters, sprockets, hinge_objects, miter_inputs = {}, {}, {}, {}
pin_mesh = mesh_of(cylinder((0, 2.25, 0), .6, 320, vertices=24))
for side, cx in (('left', K.CORNER_LEFT), ('right', K.CORNER_RIGHT)):
    shutters[side] = [place('P07' if i == 0 else 'P06', f'S_{side.upper()}_SLAT_{i:02d}') for i in range(K.SLATS)]
    hinge_objects[side] = []
    for index in range(K.SLATS+1):
        pin = object_from_mesh(f'S_{side}_STEEL_PIN_{index:02d}', pin_mesh, 'metal', False)
        pin['part'] = '1.2 mm stainless pin, 320 mm long; retained by closed guide walls'
        wheels = [place('P08', f'S_{side}_{end}_ROLLER_{index:02d}') for end in ('front', 'rear')]
        hinge_objects[side].append((pin, wheels))
    gear = place('P09', f'S_{side}_DRIVE_WHEEL')
    gear.location = (cx, 0, K.CENTRE_Z)
    sprockets[side] = gear
    transform = np.eye(4)
    transform[:3, 3] = [cx, 0, K.CENTRE_Z]
    place('P10', f'S_{side}_DRIVE_COVER', transform)
    miter_inputs[side] = D.install(side, cx, K.CENTRE_Z, gear, cylinder, box, mesh_of, object_from_mesh)

lift,lead_rotors,lift_report=L.install(ROOT,scene,K,original,box,cylinder,mesh_of,object_from_mesh,asset,place)
# Animate all hinged links from evaluated, fixed-pitch geometry. New lid motion
# finishes before the original R3 floor starts rising at frame 72.
previous_phase = {}
motion_rows = []
for frame in range(1, 241):
    progress = K.travel_at(frame)
    lift.location.z = K.lift_at(frame)
    lift.keyframe_insert('location',frame=frame)
    for rotor in lead_rotors:
        rotor.rotation_euler.z=2*math.pi*K.lift_at(frame)
        rotor.keyframe_insert('rotation_euler',frame=frame)
    for side in ('left', 'right'):
        points, distances = K.hinges(progress, side)
        for index, obj in enumerate(shutters[side]):
            obj.matrix_world = Matrix(K.slat_matrix(points[index], points[index+1], side))
            obj.keyframe_insert('location', frame=frame)
            obj.keyframe_insert('rotation_euler', frame=frame)
        for (point, (pin, wheels)) in zip(points, hinge_objects[side]):
            pin.location = (point[0], 0, point[1])
            pin.keyframe_insert('location', frame=frame)
            for wheel, y in zip(wheels, (2.25, 319.75)):
                wheel.location = (point[0], y, point[1])
                wheel.keyframe_insert('location', frame=frame)
        angle = K.phase(points, distances, side)
        step = 2*math.pi/K.TEETH
        if side in previous_phase:
            angle += round((previous_phase[side]-angle)/step)*step
        previous_phase[side] = angle
        sprockets[side].rotation_euler.y = angle
        sprockets[side].keyframe_insert('rotation_euler', frame=frame)
        for rotor in miter_inputs[side]:
            rotor.rotation_euler.y = -angle
            rotor.keyframe_insert('rotation_euler', frame=frame)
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
                    (108, 'CARGO FLOOR FLUSH Z128'), (168, 'FLOOR DOWN'), (192, 'START CLOSE'), (240, 'BOTH CLOSED')]:
    scene.timeline_markers.new(text, frame=frame)
scene['description'] = 'Two opposed internally-stored articulated shutters; two added gearmotors; direct vertical 62 mm lift; only base and cargo floor'
scene['units'] = 'mm'
scene['physical_tested'] = False
scene.frame_set(108)
bpy.context.view_layer.update()
for screen in bpy.data.screens:
    for area in screen.areas:
        if area.type == 'VIEW_3D':
            area.spaces.active.clip_end = 10000
            area.spaces.active.region_3d.view_distance = 560
            area.spaces.active.region_3d.view_location = (127, 162, 90)
            area.spaces.active.shading.color_type = 'MATERIAL'
bpy.ops.wm.save_as_mainfile(filepath=str(ROOT / 'r3_compact_direct_lift.blend'), compress=True)

# The print-only copy excludes all inherited metal hardware and all motors.
for obj in list(scene.objects):
    if obj.type in ('MESH', 'CURVE', 'FONT') and obj not in PRINT.objects.values():
        bpy.data.objects.remove(obj, do_unlink=True)
scene['description'] = 'Only printable enclosure/shutters and their existing animation. Print individual STL using quantities.'
bpy.ops.wm.save_as_mainfile(filepath=str(OUT / 'printed_parts_only.blend'), compress=True)

report={'revision':'R3-COMPACT-DIRECT-H128','source_sha256':source_sha,'previous_height_mm':140,
        'outside_mm':[255,324,K.HEIGHT],'height_reduction_from_previous_mm':140-K.HEIGHT,
        'payload_design_kg':1.2,'unit':'mm','parts':rows,'shutter_count':2,
        'slats_per_shutter':K.SLATS,'slat_pitch_mm':K.PITCH,'sprocket_teeth':K.TEETH,
        'nominal_guide_feed_mm':K.TRAVEL,'floor_count':2,'new_lift_motor_count':2,'lid_motor_count':2,
        'lift':lift_report,'motion_samples':motion_rows,'removed_original_objects':deleted,
        'guide_retainer_bolt_centres_xz_mm':bolt_points,
        'physical_print_tested':False,'powered_motion_tested':False}
(OUT/'print_manifest.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
with (OUT/'PRINT_LIST.csv').open('w',newline='',encoding='utf-8-sig') as handle:
    writer=csv.writer(handle);writer.writerow(['ID','STL','부품명','수량','X_mm','Y_mm','Z_mm','체적_cm3'])
    for row in rows:
        writer.writerow([row['id'],row['file'],row['name_ko'],row['quantity'],*row['dimensions_mm'],row['volume_mm3']/1000])
assert hashlib.sha256(SOURCE.read_bytes()).hexdigest()==source_sha
print('BUILD_COMPLETE',len(rows),'STL types',sum(r['quantity'] for r in rows),'printed pieces',flush=True)
