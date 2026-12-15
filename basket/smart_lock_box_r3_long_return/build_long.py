"""R3-LIFT with a single articulated shutter stored along the long axis via one wall into a bottom duct.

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


def track_band(radius,y0,y1):
    band=box((K.CORNER_LEFT,y0,K.TOP-radius),(K.LEAD_LEFT+radius,y1,K.TOP+radius))
    band+=box((K.CORNER_LEFT-K.RADIUS-radius,y0,K.LOWER_CENTRE_Z),(K.CORNER_LEFT-K.RADIUS+radius,y1,K.CENTRE_Z))
    band+=box((K.CORNER_LEFT,y0,K.BOTTOM_TRACK-radius),(280,y1,K.BOTTOM_TRACK+radius))
    for cz,upper in [(K.CENTRE_Z,True),(K.LOWER_CENTRE_Z,False)]:
        ring=cylinder((K.CORNER_LEFT,y0,cz),K.RADIUS+radius,y1-y0,vertices=192)
        ring-=cylinder((K.CORNER_LEFT,y0-.1,cz),K.RADIUS-radius,y1-y0+.2,vertices=192)
        loz,hiz=(cz,cz+K.RADIUS+radius+1) if upper else (cz-K.RADIUS-radius-1,cz)
        ring^=box((K.CORNER_LEFT-K.RADIUS-radius-1,y0-.1,loz),(K.CORNER_LEFT,y1+.1,hiz))
        band+=ring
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


bpy.ops.wm.read_factory_settings(use_empty=True)
bpy.context.preferences.filepaths.save_version = 0
scene=bpy.context.scene
scene.name='R3_LONG_AXIS_FLOOR_RETURN'
scene.frame_set(1)
bpy.context.view_layer.update()
source_sha=hashlib.sha256(SOURCE.read_bytes()).hexdigest()
original={}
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


# Two working floors, plus a separate thin under-floor shutter duct.
body=box((0,0,0),(K.WIDTH,K.DEPTH,K.BASE))
body+=box((0,0,-7.5),(K.WIDTH,6,K.HEIGHT))
body-=box((25,-.1,6),(K.WIDTH-14,6.1,56))
body+=box((0,K.DEPTH-4.5,-7.5),(K.WIDTH,K.DEPTH,K.HEIGHT))
body+=box((0,6,-7.5),(4,K.DEPTH-4.5,K.HEIGHT))+box((K.WIDTH-2,6,-7.5),(K.WIDTH,K.DEPTH-4.5,K.HEIGHT))
body+=box((18,11,K.BASE),(21,K.DEPTH-11,K.TOP-22))
body+=box((0,9,K.HEIGHT-2),(23.5,K.DEPTH-4.5,K.HEIGHT))+box((K.WIDTH-17,9,K.HEIGHT-2),(K.WIDTH,K.DEPTH-4.5,K.HEIGHT))
body-=track_band(2.1,2,6.01)
body-=track_band(2.1,K.DEPTH-4.51,K.DEPTH-1.5)
# The lower quarter turn passes through the left edge of the equipment base;
# keep that turn open across the entire width of the shutter, not only pins.
turn_clear=cylinder((K.CORNER_LEFT,6,K.LOWER_CENTRE_Z),K.RADIUS+3.7,K.DEPTH-10.5,vertices=192)
turn_clear-=cylinder((K.CORNER_LEFT,5.9,K.LOWER_CENTRE_Z),K.RADIUS-3.7,K.DEPTH-10.3,vertices=192)
turn_clear^=box((0,5.9,K.LOWER_CENTRE_Z-K.RADIUS-4),(K.CORNER_LEFT,K.DEPTH-4.4,K.LOWER_CENTRE_Z))
body-=turn_clear
for cz in (K.CENTRE_Z,K.LOWER_CENTRE_Z):
    cx=K.CORNER_LEFT
    body-=cylinder((cx,-.1,cz),K.RADIUS+1.3,6.2,vertices=128)
    body-=cylinder((cx,-.1,cz),15.9,1.7,vertices=128)
    for angle in (30,150,210,330):
        a=math.radians(angle)
        body-=cylinder((cx+14*math.cos(a),1.4,cz+14*math.sin(a)),.8,4.8)
# Make the small lower motor's installation pocket in the existing base.
lower_housing=D.housing(K.CORNER_LEFT,K.LOWER_CENTRE_Z,'left',box,cylinder)
for d in [(0,0,0),(.2,0,0),(-.2,0,0),(0,.2,0),(0,-.2,0),(0,0,.2),(0,0,-.2)]:
    body-=lower_housing.translate(d)
body-=D.clearance(K.CORNER_LEFT,K.LOWER_CENTRE_Z,'left',box,cylinder)
body-=box((34,10.8,2.2),(36.5,14.7,4.1))
for y0,y1 in [(5.8,9.2),(K.DEPTH-6.7,K.DEPTH-4.3)]:
    body-=box((4.8,y0,-.1),(10.2,y1,4.2))
body-=box((16.3,8.3,4.05),(22.2,15.2,6.2))
bolt_points=[(20,35),(20,65),(20,48),(50,K.TOP-3.5),*[(x,K.TOP-16) for x in (120,190,274,295)],(80,0),(180,0),(285,0)]
for x in (80,180,285):
    for y0,y1 in [(5.8,9.2),(K.DEPTH-6.7,K.DEPTH-4.3)]:body-=box((x-4,y0,-.1),(x+4,y1,2.4))
for x,z in bolt_points:
    body-=cylinder((x,1,z),.8,6)
    body-=cylinder((x,K.DEPTH-5.5,z),.8,4.5)
for x,z in L.top_mount_points():body-=cylinder((x,1,z),.8,5.1)
for x,z in L.rear_mount_points():body-=cylinder((x,K.DEPTH-4.6,z),.8,4.4)
for x in (29,K.WIDTH-26):
    body+=box((x-4,5.5,49),(x+4,15,58))
    body-=cylinder((x,1,51),1.2,15)
body=L.base_features(body,box,cylinder)
# Right-side lock mounting pad. Actual latch/strike geometry depends on the
# user's lock model; no actuator is silently substituted or included.
body+=box((K.WIDTH-8,K.DEPTH/2-25,K.HEIGHT-30),(K.WIDTH-1.9,K.DEPTH/2+25,K.HEIGHT-8))
for y in (K.DEPTH/2-17,K.DEPTH/2+17):
    for z in (K.HEIGHT-24,K.HEIGHT-14):
        body-=cylinder((K.WIDTH-8.1,y,z),1.25,6.3,axis='X')
bottom_screws=[(x,y) for x in (4,K.WIDTH-4) for y in (26,K.DEPTH/2,K.DEPTH-26)]
for x,y in bottom_screws:
    body+=cylinder((x,y,-7.5),3.5,7.6,axis='Z')
    body-=cylinder((x,y,-7.6),.8,5.1,axis='Z')
asset('P01','long_return_case','긴 방향 개폐·바닥 수납 케이스',body,1,'body',True)
place('P01','S_CASE')
panel=box((25.5,1,6.5),(K.WIDTH-14.5,5,55.5))
for x in (29,K.WIDTH-26):panel-=cylinder((x,.9,51),1.7,4.2)
panel-=cylinder((K.WIDTH-59,.9,13),2.5,4.2)
panel-=cylinder((K.CORNER_LEFT,.9,K.LOWER_CENTRE_Z),16.0,4.2,vertices=128)
asset('P02','service_panel','1층 정비 패널',panel,1)
place('P02','S_SERVICE_PANEL')
bottom=box((0,0,K.DUCT_BOTTOM),(K.WIDTH,K.DEPTH,-7.5))
for x,y in bottom_screws:
    bottom-=cylinder((x,y,K.DUCT_BOTTOM-.1),1.2,1.7,axis='Z')
    bottom-=md.Manifold.cylinder(1,2.2,1.2,64).translate((x,y,K.DUCT_BOTTOM))
asset('P03','bottom_return_cover','바닥 덮개 수납 통로·탈착 패널',bottom,1,'body')
place('P03','S_BOTTOM_RETURN_COVER')

def retainer(y0,y1,front):
    part=box((0,y0,K.HEIGHT-32),(K.WIDTH,y1,K.HEIGHT))
    part+=box((5,y0,-7.3),(22,y1,K.HEIGHT-32))
    part+=box((5,y0,-7.3),(K.WIDTH,y1,2.2))
    part-=track_band(1.,y0-.1,y1+.1)
    for x,z in bolt_points:part-=cylinder((x,y0-1,z),1.2,y1-y0+2)
    if front:
        part+=box((16.5,8.5,4.2),(22,15,6))
        for cz in (K.CENTRE_Z,K.LOWER_CENTRE_Z):
            part+=D.housing(K.CORNER_LEFT,cz,'left',box,cylinder)
            part-=D.clearance(K.CORNER_LEFT,cz,'left',box,cylinder)
        for x,z in L.top_mount_points():part-=cylinder((x,y0-.1,z),1.2,y1-y0+.2)
    else:
        for x,z in L.rear_mount_points():part-=cylinder((x,y0-.1,z),1.2,y1-y0+.2)
        for x,z in bolt_points:part-=md.Manifold.cylinder(1,2.2,1.2,64).rotate((-90,0,0)).translate((x,y0,z))
    for d in ((0,0,0),(.15,0,0),(-.15,0,0),(0,.15,0),(0,-.15,0),(0,0,.15),(0,0,-.15)):
        part-=body.translate(d)
    # Discard sub-mm screw-pocket shavings disconnected by clearance cuts.
    return md.Manifold.batch_boolean([p for p in part.decompose() if p.volume()>1],md.OpType.Add)
asset('P04','front_return_track','앞 상하 구동부·복귀 레일',retainer(6,9,True),1)
place('P04','S_FRONT_RETAINER')
asset('P05','rear_return_track','뒤 복귀 레일',retainer(K.DEPTH-6.5,K.DEPTH-4.5,False),1)
place('P05','S_REAR_RETAINER')

def slat(leading=False):
    # Alternating knuckles interleave across the 235 mm span. The 0.6 mm axial
    # spaces are assembly clearances; hinge holes accept separate steel pins.
    value = box((.25, 11.5, 1.6), (K.PITCH-.25, K.DEPTH-8.5, 3.4))
    edges = [(0, 0), (K.PITCH, 1)]
    span, cells = K.DEPTH-20., 18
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
        value += box((-2.1, 11.5, 1.6), (.5, K.DEPTH-8.5, 3.4))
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


asset('P06', 'hinged_slat', '분절 덮개 슬랫', slat(), K.SLATS-1, 'shutter')
asset('P07', 'leading_slat', '긴 방향 닫힘 선단 슬랫', slat(True), 1, 'shutter')
roller = cylinder((0, 0, 0), 1.7, 2.5, vertices=48) - cylinder((0, -.1, 0), .75, 2.7, vertices=48)
asset('P08', 'guide_roller', '힌지 끝 가이드 롤러', roller, 2*(K.SLATS+1), 'rail')
sprocket = drive_profile()
sprocket -= cylinder((0, 2.1, 0), 3.55, 4)
# Two radial screw passages align with M2 tapped holes added to the brass hub.
for angle in (0, 90):
    sprocket -= cylinder((2, 4.25, 0), 1.1, 10, axis='X').rotate((0, angle, 0))
asset('P09', 'drive_sprocket', '12톱니 모터 구동 휠', sprocket, 2, 'gear')

cover = cylinder((0, 0, 0), 15.7, 1.5, vertices=128) - cylinder((0, -.1, 0), 2.2, 1.7)
for angle in (30, 150, 210, 330):
    a = math.radians(angle)
    cover -= cylinder((14*math.cos(a), -.1, 14*math.sin(a)), 1.2, 1.7)
asset('P10', 'drive_wheel_cover', '구동 휠 보호·이탈 방지 덮개', cover, 2, 'rail')

shutters=[place('P07' if i==0 else 'P06',f'S_LEFT_SLAT_{i:02d}') for i in range(K.SLATS)]
hinge_objects=[]
pin_mesh=mesh_of(cylinder((0,2.25,0),.6,K.DEPTH-4,vertices=24))
for i in range(K.SLATS+1):
    pin=object_from_mesh(f'S_left_STEEL_PIN_{i:02d}',pin_mesh,'metal',False)
    pin['part']='diameter1.2 x251mm stainless hinge pin'
    wheels=[place('P08',f'S_left_{end}_ROLLER_{i:02d}') for end in ('front','rear')]
    hinge_objects.append((pin,wheels))
sprockets,miter_inputs={},{}
for drive,cz in [('upper',K.CENTRE_Z),('lower',K.LOWER_CENTRE_Z)]:
    gear=place('P09',f'S_{drive}_DRIVE_WHEEL');gear.location=(K.CORNER_LEFT,0,cz)
    sprockets[drive]=gear
    t=np.eye(4);t[:3,3]=[K.CORNER_LEFT,0,cz]
    place('P10',f'S_{drive}_DRIVE_COVER',t)
    miter_inputs[drive]=D.install('left',K.CORNER_LEFT,cz,gear,cylinder,box,mesh_of,object_from_mesh,label=drive)
lift,lead_rotors,lift_report=L.install(ROOT,scene,K,original,box,cylinder,mesh_of,object_from_mesh,asset,place)
for i,(x,z) in enumerate(bolt_points):
    front=cylinder((x,3,z),1,6)+cylinder((x,9,z),1.8,1.4)
    rear=md.Manifold.cylinder(1,2.2,1.2,64).rotate((-90,0,0)).translate((x,K.DEPTH-6.5,z))+cylinder((x,K.DEPTH-5.6,z),1,4.1)
    for end,shape in [('FRONT',front),('REAR',rear)]:
        o=object_from_mesh(f'C_TRACK_{end}_M2_{i}',mesh_of(shape),'metal',False)
        o['thread_contact_with']=['S_CASE'];o['part']='M2x6 low head front / M2x5 countersunk rear'
for i,(x,y) in enumerate(bottom_screws):
    shape=md.Manifold.cylinder(1,2.2,1.2,64).translate((x,y,K.DUCT_BOTTOM))+cylinder((x,y,K.DUCT_BOTTOM+.9),1,5.1,axis='Z')
    o=object_from_mesh(f'C_BOTTOM_M2_{i}',mesh_of(shape),'metal',False)
    o['thread_contact_with']=['S_CASE'];o['part']='M2x6 countersunk bottom cover screw'
lock=bpy.data.objects.new('OPPOSITE_PASSIVE_LOCK_MOUNT_8x36x20',None)
scene.collection.objects.link(lock)
lock.empty_display_type='CUBE';lock.location=(K.WIDTH-12,K.DEPTH/2,K.HEIGHT-19);lock.scale=(4,18,10)
lock['note']='Lock provision only. Select final lock/strike before drilling the leading slat. Mount: 34mm Y x10mm Z spacing, four M3 pilot holes.'
previous_phase={};motion_rows=[]
for frame in range(1,241):
    progress=K.travel_at(frame)
    lift.location.z=K.lift_at(frame);lift.keyframe_insert('location',frame=frame)
    for rotor in lead_rotors:
        rotor.rotation_euler.z=2*math.pi*K.lift_at(frame)
        rotor.keyframe_insert('rotation_euler',frame=frame)
    points,distances=K.hinges(progress)
    for i,obj in enumerate(shutters):
        obj.matrix_world=Matrix(K.slat_matrix(points[i],points[i+1]))
        obj.keyframe_insert('location',frame=frame);obj.keyframe_insert('rotation_euler',frame=frame)
    for point,(pin,wheels) in zip(points,hinge_objects):
        pin.location=(point[0],0,point[1]);pin.keyframe_insert('location',frame=frame)
        for wheel,y in zip(wheels,(2.25,K.DEPTH-4.25)):
            wheel.location=(point[0],y,point[1]);wheel.keyframe_insert('location',frame=frame)
    for drive in ('upper','lower'):
        angle=K.phase(points,distances,drive);step=2*math.pi/K.TEETH
        if drive in previous_phase:angle+=round((previous_phase[drive]-angle)/step)*step
        previous_phase[drive]=angle
        sprockets[drive].rotation_euler.y=angle;sprockets[drive].keyframe_insert('rotation_euler',frame=frame)
        for rotor in miter_inputs[drive]:
            rotor.rotation_euler.y=-angle;rotor.keyframe_insert('rotation_euler',frame=frame)
    if frame in (1,44,72,108,168,192,216,240):
        motion_rows.append({'frame':frame,'feed_mm':progress,'hinge_centres_xz':points.tolist(),
                            'upper_phase_rad':previous_phase['upper'],'lower_phase_rad':previous_phase['lower']})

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
for frame, text in [(1, 'SHUTTER CLOSED AT RIGHT'), (44, 'OPENING VIA LEFT TO FLOOR'), (72, 'SHUTTER STORED IN FLOOR'),
                    (108, 'CARGO FLOOR FLUSH Z112'), (168, 'FLOOR DOWN'), (192, 'START CLOSE'), (240, 'SHUTTER CLOSED AT RIGHT')]:
    scene.timeline_markers.new(text, frame=frame)
scene['description'] = 'One articulated shutter travels along world Y / 324mm long axis into bottom duct. Two shutter motors plus two direct lift motors. No weight/pressure sensing or powered lock.'
# Build coordinates put travel on X for the proven rail topology. Rotate the
# complete mechanism to preserve the outside world footprint 255 x 324mm.
assembly=bpy.data.objects.new('LONG_AXIS_ASSEMBLY',None)
scene.collection.objects.link(assembly)
for obj in list(scene.objects):
    if obj != assembly and obj.parent is None:obj.parent=assembly
assembly.rotation_euler.z=math.pi/2
assembly.location=(K.DEPTH,0,0)
scene['feed_axis_world']='Y / 324mm long side'
scene['pressure_sensing']=False
scene['actuator_count']=4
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
bpy.ops.wm.save_as_mainfile(filepath=str(ROOT / 'r3_long_axis_floor_return.blend'), compress=True)

# The print-only copy excludes all inherited metal hardware and all motors.
for obj in list(scene.objects):
    if obj.type in ('MESH', 'CURVE', 'FONT') and obj not in PRINT.objects.values():
        bpy.data.objects.remove(obj, do_unlink=True)
scene['description'] = 'Only printable enclosure/shutters and their existing animation. Print individual STL using quantities.'
bpy.ops.wm.save_as_mainfile(filepath=str(OUT / 'printed_parts_only.blend'), compress=True)

report={'revision':'R3-LONG-AXIS-FLOOR-RETURN-H121','source_sha256':source_sha,'previous_height_mm':140,
        'outside_mm':[255,324,K.TOTAL_HEIGHT],'height_reduction_from_previous_mm':140-K.TOTAL_HEIGHT,
        'payload_design_kg':1.2,'unit':'mm','parts':rows,'shutter_count':1,
        'slats_per_shutter':K.SLATS,'bottom_duct_mm':9,'weighing_retained':False,'pressure_sensing':False,'actuator_count':4,'feed_axis_world':'Y / 324mm long side','position_switches_included':False,'lock_mount_only':True,'datum_z_bottom_mm':K.DUCT_BOTTOM,'slat_pitch_mm':K.PITCH,'sprocket_teeth':K.TEETH,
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
