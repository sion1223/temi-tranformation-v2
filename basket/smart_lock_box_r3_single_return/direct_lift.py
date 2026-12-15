"""Compact direct lead-screw lift: no ramp, horizontal slider or middle deck."""
import hashlib
import json
import math
from pathlib import Path
import bpy
import manifold3d as md
import numpy as np
from mathutils import Matrix
import kinematics as K
UPPER_SHIFT=K.HEIGHT-128.

MOTORS = (100., 161.)
GUIDES = (75., 186.)
REAR_GUIDES = (33., 228.5)
AXIS_Y = 16.
SHAFT_BOTTOM, SHAFT_TOP = 7., 117.+UPPER_SHIFT
MOTOR_BOTTOM, MOTOR_TOP = 6., 34.2
LEAD_TOP = 117.5+UPPER_SHIFT
BEARING_BOTTOM, BEARING_LENGTH = 13.5, 35.
NUT_BOTTOM, NUT_TOP = 37.7, 47.2

def top_mount_points():
    return [(x+dx, 115.+UPPER_SHIFT) for x in GUIDES for dx in (-6, 6)]

def rear_mount_points():
    return [(x+dx,115.+UPPER_SHIFT) for x in REAR_GUIDES for dx in (-6,6)]

def motor_shape(x,shape):
    # The second drive supports the REAR of the frame. This removes the
    # long front-only cantilever moment from the small guide bearings.
    return shape if x == MOTORS[0] else shape.translate((-x,-161,0)).rotate((0,0,180)).translate((x,161,0))

def rear_shape(shape):
    return shape.mirror((0,1,0)).translate((0,322,0))

def base_features(body, box, cylinder):
    for x in MOTORS:
        for dx in (-10, 10):
            body -= cylinder((x+dx, 37.5 if x == MOTORS[0] else 284.5, .8), 1.25, 3.3, axis='Z')
    for x in (*GUIDES,*REAR_GUIDES):
        for dx in (-6, 6):
            body -= cylinder((x+dx, AXIS_Y if x in GUIDES else 306, .8), .8, 3.3, axis='Z')
    # PCB standoffs occupy only the first-floor electronics area.
    for x in (95, 175):
        for y in (100, 250):
            body += cylinder((x, y, 4), 3.5, 8, axis='Z')
            body -= cylinder((x, y, 7), 1.2, 5.1, axis='Z')
    return body

def install(root, scene, K, original, box, cylinder, mesh_of, object_from_mesh, asset, place):
    lift = bpy.data.objects.new('DIRECT_LIFT_Z', None)
    scene.collection.objects.link(lift)
    records, purchased, moving = [], [], []
    path = Path(root)/'print_ready/reference/fabrication'
    path.mkdir(parents=True, exist_ok=True)

    def component(name, shape, movement=False, material='aluminium', purchased_part=None):
        mesh = mesh_of(shape)
        assert mesh.is_watertight and mesh.is_winding_consistent and mesh.volume > 0, name
        obj = object_from_mesh(name, mesh, 'metal', False)
        if movement:
            obj.parent = lift
            moving.append(name)
        obj['kind'] = 'purchased_envelope' if purchased_part else 'fabrication'
        obj['material'] = material
        if purchased_part:
            obj['part'] = purchased_part
            purchased.append({'object': name, 'part': purchased_part})
        else:
            export = mesh.copy()
            low = export.bounds[0].copy()
            export.apply_translation(-low)
            filename = name+'.stl'
            export.export(path/filename)
            density = {'aluminium': .0027, 'steel': .00785, 'PC_sheet': .0012, 'brass': .0085}[material]
            records.append({'object': name, 'file': filename, 'quantity': 1,
                            'material': material, 'dimensions_mm': export.extents.tolist(),
                            'volume_mm3': float(mesh.volume), 'estimated_mass_g': float(mesh.volume)*density,
                            'moving': movement, 'reference_origin_in_assembly_mm': low.tolist(),
                            'sha256': hashlib.sha256((path/filename).read_bytes()).hexdigest()})
        return obj

    # Open perimeter frame and vertical ribs, leaving the lower electronics
    # floor exposed. This is not a third full-area horizontal floor.
    frame = box((60,31,32),(202,67,35)) + box((25.5,285,32),(236,291,35))
    for x in (60,194):
        frame += box((x,40,32),(x+8,307,35))
    for x in (60,199):
        frame += box((x,40,18),(x+3,299,32.1))
    for x in (*GUIDES,*REAR_GUIDES):
        holder = box((x-7.5,9.3,13),(x+7.5,23.5,49))
        # Through bore allows axial bearing insertion. Rear split ears clamp
        # the bearing with an M2.5 through bolt, instead of captive end lips.
        holder += box((x-7.5,22,20),(x+7.5,27.5,29))
        holder -= cylinder((x,AXIS_Y,12.9),6.05,36.2,axis='Z')
        holder -= box((x-.4,AXIS_Y,12.9),(x+.4,27.6,49.1))
        holder -= cylinder((x-7.6,25,24.5),1.4,15.2,axis='X')
        holder += box((x-7.5,23,32),(x+7.5,32.5,35))
        frame += holder if x in GUIDES else rear_shape(holder)
    for x in MOTORS:
        # The flange rests ON this 3mm metal plate. M3 screws enter from
        # above the flange and thread into the plate; no nuts by the stem.
        bracket = box((x-11,9.4,41),(x+11,33.8,44))
        bracket += box((x-11,30.8,32),(x+11,33.8,44))
        bracket -= cylinder((x,AXIS_Y,40.9),4.15,3.2,axis='Z')
        for angle in (90,210,330):
            a=math.radians(angle)
            bracket -= cylinder((x+6.35*math.cos(a),AXIS_Y+6.35*math.sin(a),40.9),1.25,3.2,axis='Z')
        frame += motor_shape(x,bracket)
    for x in (123.25,138.25):
        frame -= cylinder((x,54,31.9),3.2,3.2,axis='Z')
    for x in (66,196):
        for y in (52,288):
            frame -= cylinder((x,y,31.9),1.65,3.2,axis='Z')
    component('F01_open_lift_frame',frame,True)

    fixed_spacer=box((112.75,42,35),(148.75,67,38))
    loaded_spacer=box((115.75,147,60),(145.75,172,63))
    for x in (123.25,138.25):
        fixed_spacer -= cylinder((x,54,34.9),3.2,3.2,axis='Z')
        loaded_spacer -= cylinder((x,160,59.9),3.2,3.2,axis='Z')
    component('F02_cell_fixed_spacer_3mm',fixed_spacer,True)
    component('F03_cell_loaded_spacer_3mm',loaded_spacer,True)
    cell = component('C_LOAD_CELL_L6D_3kg',original['cell'].translate((0,0,-6)),True,purchased_part='Zemic L6D-C3-3kg-0.40B; original envelope retained')
    cell['intentional_mating'] = 'cell_fasteners'
    tray = original['tray'].translate((0,0,-15)) ^ box((24,20,0),(237.5,317,150))
    tray += box((24,315.5,63),(237.5,317,66))
    # Rear guide clamps stay within the box. Open corner reliefs let the tray
    # pass them; a 4.2mm hole clears the rear integrated screw.
    tray -= box((23.9,297.5,62.9),(42,317.1,66.1))
    tray -= box((220,297.5,62.9),(237.6,317.1,66.1))
    tray -= cylinder((161,306,62.9),2.1,3.2,axis='Z')
    tray_obj=component('C_CARGO_TRAY',tray,True)
    tray_obj['load_path']='Tray > 3mm spacer > L6D free end > fixed end > 3mm spacer > open frame > two lead screw nuts > base'
    for x in (123.25,138.25):
        fixed=component(f'C_CELL_FIXED_M6_{x}',cylinder((x,54,32),3,15,axis='Z'),True,'steel','M6 fixed-end fastener envelope, final length matched to cell thread')
        fixed['intentional_mating']='cell_fasteners'
        loaded=cylinder((x,160,55),3,10,axis='Z')+cylinder((x,160,64.55),5.3,1.4,axis='Z')
        bolt=component(f'C_CELL_LOADED_M6_{x}',loaded,True,'steel','M6 flush loaded-end fastener, short spacer revision')
        bolt['intentional_mating']='cell_fasteners'
    for x in (66,196):
        for y in (52,288):
            stop=component(f'F04_overload_stop_{x}_{y}',cylinder((x,y,35),2,27.2,axis='Z'),True,'steel')
            stop['gap_to_tray_mm']=.8
    # Vertical, thin moving skirts contain loose cargo without a fixed deck.
    # The front skirt clears the direct drive carriers and screws.
    guards=[('left',(25,29,52),(25.8,297.5,63)),('right',(235.7,29,52),(236.5,297.5,63)),
            ('front',(25.8,27,58),(235.7,27.8,63)),('rear',(42,315.2,52),(220,316,63))]
    for side,lo,hi in guards:
        component('F05_moving_guard_'+side,box(lo,hi),True,'PC_sheet')

    # NEMA8 motors and factory-shortened lead screws. Nut triangle geometry
    # uses the actual three-hole, 12.7 mm bolt circle drawing.
    rotors=[]
    for x in MOTORS:
        motor=box((x-10,6,6),(x+10,26,34.2))
        for dx in (-7.7,7.7):
            for dy in (-7.7,7.7):
                motor -= cylinder((x+dx,AXIS_Y+dy,31.8),1,2.5,axis='Z')
        motor += cylinder((x,AXIS_Y,34.2),8,1.5,axis='Z')
        motor -= cylinder((x,AXIS_Y,34.1),1.8,1.7,axis='Z')
        component(f'C_DIRECT_MOTOR_{x}',motor_shape(x,motor),purchased_part='StepperOnline 8E11S0504SC5-100RS; 20x20x28.2 mm, 0.5 A/phase')
        screw=component(f'C_LEAD_SCREW_{x}',cylinder((0,0,MOTOR_TOP),1.75,LEAD_TOP-MOTOR_TOP,axis='Z'),False,'steel',f'Integrated Tr3.5x1 lead screw; factory length {LEAD_TOP-MOTOR_TOP:.1f}mm from motor face, not stock100mm')
        screw.location=(x,AXIS_Y if x == MOTORS[0] else 306,0)
        rotors.append(screw)
        disks=[md.CrossSection.circle(3.175,48).translate((6.35*math.cos(math.radians(a)),6.35*math.sin(math.radians(a)))) for a in (90,210,330)]
        triangle=md.CrossSection.batch_boolean(disks,md.OpType.Add).hull()
        nut=triangle.extrude(3.2).translate((x,AXIS_Y,44)) + cylinder((x,AXIS_Y,37.7),4,6.3,axis='Z')
        nut-=cylinder((x,AXIS_Y,37.6),1.8,9.8,axis='Z')
        for angle in (90,210,330):
            a=math.radians(angle)
            nut-=cylinder((x+6.35*math.cos(a),AXIS_Y+6.35*math.sin(a),43.9),1.6,3.4,axis='Z')
        obj=component(f'C_LEAD_NUT_{x}',motor_shape(x,nut),True,purchased_part='Supplied POM nut, length9.5 / flange3.2 / 3x diameter3.2 at PCD12.7')
        obj['thread_envelope']=True
    for x in (*GUIDES,*REAR_GUIDES):
        y=AXIS_Y if x in GUIDES else 306
        component(f'F06_guide_shaft_{x}',cylinder((x,y,SHAFT_BOTTOM),3,SHAFT_TOP-SHAFT_BOTTOM,axis='Z'),False,'steel')
        bearing=cylinder((x,y,13.5),6,35,axis='Z')-cylinder((x,y,13.4),3.02,35.2,axis='Z')
        component(f'C_LM6LUU_{x}',bearing,True,purchased_part='LM6LUU long linear bearing, 6x12x35 mm')

    # Printed motor mount: the motor face takes thrust through four M2 bolts.
    mount=box((-13,6,34.2),(13,30.5,37.2))+box((-13,27.5,4),(13,30.5,37.2))+box((-15,27.5,4),(15,43.5,7.2))
    mount-=cylinder((0,AXIS_Y,34.1),8.15,3.3,axis='Z')
    for dx in (-7.7,7.7):
        for dy in (-7.7,7.7):
            mount-=cylinder((dx,AXIS_Y+dy,34.1),1.1,3.3,axis='Z')
    for dx in (-10,10):
        mount-=cylinder((dx,37.5,3.9),1.7,3.4,axis='Z')
    asset('P11','direct_motor_mount','수직 직동 모터 고정대',mount,2)
    for x in MOTORS:
        t=np.eye(4);t[0,3]=x
        if x != MOTORS[0]:
            t[0,0]=t[1,1]=-1;t[1,3]=322
        place('P11',f'S_DIRECT_MOTOR_MOUNT_{x}',t)
    low=box((-8.5,9,4),(8.5,19.5,12))-cylinder((0,AXIS_Y,6.8),3.05,5.3,axis='Z')
    low-=cylinder((0,8.9,9),.8,4.2)
    for dx in (-6,6):
        low-=cylinder((dx,AXIS_Y,3.9),1.2,8.2,axis='Z')
        low-=cylinder((dx,AXIS_Y,10.4),2,1.7,axis='Z')
    asset('P12','lower_guide_socket','수직 가이드 하부 소켓',low,4)
    high=box((-8.5,9,112),(8.5,19.5,118))-cylinder((0,AXIS_Y,111.9),3.05,5.3,axis='Z')
    high-=cylinder((0,8.9,115),.8,4.2)
    for dx in (-6,6):
        high-=cylinder((dx,8.9,115),1.2,10.7)
        high-=cylinder((dx,17.9,115),2.0,1.7)
    high=high.translate((0,0,UPPER_SHIFT))
    asset('P13','upper_guide_clamp','수직 가이드 상부 고정대',high,2)
    for x in GUIDES:
        t=np.eye(4);t[0,3]=x
        place('P12',f'S_LOWER_GUIDE_{x}',t)
        place('P13',f'S_UPPER_GUIDE_{x}',t)
    high_rear=box((-8.5,298,112),(8.5,317.5,118))-cylinder((0,306,111.9),3.05,5.3,axis='Z')
    high_rear-=cylinder((0,308.9,115),.8,8.7)
    for dx in (-6,6):
        high_rear-=cylinder((dx,297.9,115),1.2,19.7)
        high_rear-=cylinder((dx,297.9,115),2,1.7)
    high_rear=high_rear.translate((0,0,UPPER_SHIFT))
    asset('P14','rear_upper_guide_bridge','뒤 수직 가이드 상부 고정대',high_rear,2)
    for x in REAR_GUIDES:
        t=np.eye(4);t[0,3]=x
        place('P14',f'S_UPPER_GUIDE_{x}',t)
        t[0,0]=t[1,1]=-1;t[1,3]=322
        place('P12',f'S_LOWER_GUIDE_{x}',t)

    # Explicit envelopes for newly introduced fasteners include protruding
    # heads. Only their documented thread/pilot contacts are excluded in QA.
    def fastener(name,shape,part,movement=False,threads=()):
        obj=component(name,shape,movement,'steel',part)
        obj['thread_contact_with']=list(threads)
        return obj
    for x in MOTORS:
        for dx in (-7.7,7.7):
            for dy in (-7.7,7.7):
                shape=cylinder((x+dx,AXIS_Y+dy,32.2),1,5,axis='Z')+cylinder((x+dx,AXIS_Y+dy,37.2),1.9,1.5,axis='Z')
                fastener(f'C_MOTOR_M2_{x}_{dx}_{dy}',motor_shape(x,shape),'M2x5 socket screw, head diameter3.8 x1.5',threads=(f'C_DIRECT_MOTOR_{x}',))
        for a in (90,210,330):
            px=x+6.35*math.cos(math.radians(a));py=AXIS_Y+6.35*math.sin(math.radians(a))
            shape=cylinder((px,py,41.2),1.5,6,axis='Z')+cylinder((px,py,47.2),2.75,3,axis='Z')
            fastener(f'C_NUT_M3_{x}_{a}',motor_shape(x,shape),'M3x6; tap M3 through 3mm aluminium nut seat',True,('F01_open_lift_frame',))
        for dx in (-10,10):
            shape=cylinder((x+dx,37.5,1.2),1.5,6,axis='Z')+cylinder((x+dx,37.5,7.2),2.75,3,axis='Z')
            fastener(f'C_MOTOR_FOOT_M3_{x}_{dx}',motor_shape(x,shape),'M3x6 base mounting screw',threads=('S_CASE',))
    for x in (*GUIDES,*REAR_GUIDES):
        for dx in (-6,6):
            if x in GUIDES:
                shape=cylinder((x+dx,1.9,115),1,16)+cylinder((x+dx,17.9,115),1.9,1.4)
            else:
                shape=cylinder((x+dx,299.6,115),1,24)+cylinder((x+dx,298.2,115),1.9,1.4)
            fastener(f'C_UPPER_GUIDE_M2_{x}_{dx}',shape.translate((0,0,UPPER_SHIFT)),'M2x16 front / M2x24 rear; head diameter3.8 x1.4; counterbored',threads=('S_CASE',))
            shape=cylinder((x+dx,AXIS_Y,1.4),1,9,axis='Z')+cylinder((x+dx,AXIS_Y,10.4),1.9,1.4,axis='Z')
            if x in REAR_GUIDES: shape=rear_shape(shape)
            fastener(f'C_LOWER_GUIDE_M2_{x}_{dx}',shape,'M2x9 trimmed length, low head diameter3.8 x1.4; counterbored',threads=('S_CASE',))
        for which,z in [('LOWER',9),('UPPER',115)]:
            shape=cylinder((x,10,z),1,3)
            if x in REAR_GUIDES:
                shape=rear_shape(shape) if which=='LOWER' else cylinder((x,309,z),1,8)
            if which=='UPPER':shape=shape.translate((0,0,UPPER_SHIFT))
            fastener(f'C_GUIDE_SET_M2_{which}_{x}',shape,'M2x3 flat point; rear upper M2x8',threads=(f'S_{which}_GUIDE_{x}',))
        shape=cylinder((x-7.5,25,24.5),1.25,18,axis='X')+cylinder((x-9.5,25,24.5),2.25,2,axis='X')
        if x in REAR_GUIDES: shape=rear_shape(shape)
        fastener(f'C_BEARING_CLAMP_M25_{x}',shape,'M2.5x18 split bearing clamp bolt',True)
        nut=cylinder((x+7.5,25,24.5),2.9,2,axis='X',vertices=6)-cylinder((x+7.4,25,24.5),1.3,2.2,axis='X')
        if x in REAR_GUIDES: nut=rear_shape(nut)
        fastener(f'C_BEARING_CLAMP_NUT_{x}',nut,'M2.5 hex nut',True)

    room=bpy.data.objects.new('FIRST_FLOOR_ELECTRONICS_RESERVED_95x185x20',None)
    scene.collection.objects.link(room)
    room.empty_display_type='CUBE';room.location=(132.5,177.5,16);room.scale=(47.5,92.5,10)
    room['note']='Reserved component envelope only; no additional horizontal floor and no circuit design'
    report={'type':'two vertical integrated lead screw stepper motors', 'payload_design_kg':1.2,
            'outside_mm':[255,324,K.TOTAL_HEIGHT], 'tray_down_top_mm':K.TRAY_DOWN,'tray_up_top_mm':K.HEIGHT,
            'lift_travel_mm':K.LIFT,'cargo_rectangle_mm':[213.5,297],'closed_cargo_height_mm':K.TOP-1.9-K.TRAY_DOWN,
            'lead_cut_length_mm':LEAD_TOP-MOTOR_TOP,'lead_pitch_mm':1.,'motor_body_mm':[20,20,28.2],
            'guide_rods_mm':[6,SHAFT_TOP-SHAFT_BOTTOM],'bearing_mm':[6,12,35], 'electronics_reserved_bounds_mm':[[85,85,6],[180,270,26]],
            'guide_count':4,'motor_axes_xy_mm':[[100,16],[161,306]],
            'cargo_clear_rectangle_mm':[213.5,277.5],'rear_corner_reliefs_mm':[[18,19.5],[17.5,19.5]],
            'fabrication':records,'purchased':purchased,'moving_objects':moving,
            'removed':['S_GUARD_DECK','triangular ramps','horizontal slider','PQ12 horizontal actuator','large raised pedestal'],
            'physical_tested':False}
    (path/'FABRICATION.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    return lift,rotors,report
