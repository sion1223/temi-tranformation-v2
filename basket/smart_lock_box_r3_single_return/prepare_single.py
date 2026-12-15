"""One-time migration; emitted build_single.py is the reproducible source."""
from pathlib import Path
root=Path(__file__).resolve().parent
s=(root/'build_compact.py').read_text(encoding='utf-8')
a=s.index('def track_band(');b=s.index('\ndef orient(',a)
s=s[:a]+'''def track_band(radius,y0,y1):
    band=box((K.CORNER_LEFT,y0,K.TOP-radius),(K.LEAD_LEFT+radius,y1,K.TOP+radius))
    band+=box((K.CORNER_LEFT-K.RADIUS-radius,y0,K.LOWER_CENTRE_Z),(K.CORNER_LEFT-K.RADIUS+radius,y1,K.CENTRE_Z))
    band+=box((K.CORNER_LEFT,y0,K.BOTTOM_TRACK-radius),(190,y1,K.BOTTOM_TRACK+radius))
    for cz,upper in [(K.CENTRE_Z,True),(K.LOWER_CENTRE_Z,False)]:
        ring=cylinder((K.CORNER_LEFT,y0,cz),K.RADIUS+radius,y1-y0,vertices=192)
        ring-=cylinder((K.CORNER_LEFT,y0-.1,cz),K.RADIUS-radius,y1-y0+.2,vertices=192)
        loz,hiz=(cz,cz+K.RADIUS+radius+1) if upper else (cz-K.RADIUS-radius-1,cz)
        ring^=box((K.CORNER_LEFT-K.RADIUS-radius-1,y0-.1,loz),(K.CORNER_LEFT,y1+.1,hiz))
        band+=ring
    return band

''' +s[b:]
a=s.index('# Two floors:');b=s.index("def slat(leading=False):",a)
s=s[:a]+'''# Two working floors, plus a separate thin under-floor shutter duct.
body=box((0,0,0),(255,324,K.BASE))
body+=box((0,0,-7.5),(255,6,K.HEIGHT))
body-=box((25,-.1,6),(241,6.1,56))
body+=box((0,319.5,-7.5),(255,324,K.HEIGHT))
body+=box((0,6,-7.5),(4,319.5,K.HEIGHT))+box((253,6,-7.5),(255,319.5,K.HEIGHT))
body+=box((18,11,K.BASE),(21,313,K.TOP-22))
body+=box((0,9,K.HEIGHT-2),(23.5,319.5,K.HEIGHT))+box((238,9,K.HEIGHT-2),(255,319.5,K.HEIGHT))
body-=track_band(2.1,2,6.01)
body-=track_band(2.1,319.49,322.5)
# The lower quarter turn passes through the left edge of the equipment base;
# keep that turn open across the entire width of the shutter, not only pins.
turn_clear=cylinder((K.CORNER_LEFT,6,K.LOWER_CENTRE_Z),K.RADIUS+3.7,313.5,vertices=192)
turn_clear-=cylinder((K.CORNER_LEFT,5.9,K.LOWER_CENTRE_Z),K.RADIUS-3.7,313.7,vertices=192)
turn_clear^=box((0,5.9,K.LOWER_CENTRE_Z-K.RADIUS-4),(K.CORNER_LEFT,319.6,K.LOWER_CENTRE_Z))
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
for y0,y1 in [(5.8,9.2),(317.3,319.7)]:
    body-=box((4.8,y0,-.1),(10.2,y1,4.2))
body-=box((16.3,8.3,4.05),(22.2,15.2,6.2))
bolt_points=[(20,35),(20,65),(20,K.CENTRE_Z-24),(50,K.TOP-3.5),*[(x,K.TOP-16) for x in (120,145,205,226)],(80,0),(145,0),(220,0)]
for x in (80,145,220):
    for y0,y1 in [(5.8,9.2),(317.3,319.7)]:body-=box((x-4,y0,-.1),(x+4,y1,2.4))
for x,z in bolt_points:
    body-=cylinder((x,1,z),.8,6)
    body-=cylinder((x,318.5,z),.8,4.5)
for x,z in L.top_mount_points():body-=cylinder((x,1,z),.8,5.1)
for x,z in L.rear_mount_points():body-=cylinder((x,319.4,z),.8,4.4)
for x in (29,229):
    body+=box((x-4,5.5,49),(x+4,15,58))
    body-=cylinder((x,1,51),1.2,15)
body=L.base_features(body,box,cylinder)
# Right-side lock mounting pad. Actual latch/strike geometry depends on the
# user's lock model; no actuator is silently substituted or included.
body+=box((247,137,K.HEIGHT-30),(253.1,187,K.HEIGHT-8))
for y in (145,179):
    for z in (K.HEIGHT-24,K.HEIGHT-14):
        body-=cylinder((246.9,y,z),1.25,6.3,axis='X')
bottom_screws=[(x,y) for x in (4,251) for y in (26,162,298)]
for x,y in bottom_screws:
    body+=cylinder((x,y,-7.5),3.5,7.6,axis='Z')
    body-=cylinder((x,y,-7.6),.8,5.1,axis='Z')
asset('P01','single_return_case','한쪽 개폐·바닥 수납 케이스',body,1,'body',True)
place('P01','S_CASE')
panel=box((25.5,1,6.5),(240.5,5,55.5))
for x in (29,229):panel-=cylinder((x,.9,51),1.7,4.2)
panel-=cylinder((196,.9,13),2.5,4.2)
panel-=cylinder((K.CORNER_LEFT,.9,K.LOWER_CENTRE_Z),16.0,4.2,vertices=128)
asset('P02','service_panel','1층 정비 패널',panel,1)
place('P02','S_SERVICE_PANEL')
bottom=box((0,0,K.DUCT_BOTTOM),(255,324,-7.5))
for x,y in bottom_screws:
    bottom-=cylinder((x,y,K.DUCT_BOTTOM-.1),1.2,1.7,axis='Z')
    bottom-=md.Manifold.cylinder(1,2.2,1.2,64).translate((x,y,K.DUCT_BOTTOM))
asset('P03','bottom_return_cover','바닥 덮개 수납 통로·탈착 패널',bottom,1,'body')
place('P03','S_BOTTOM_RETURN_COVER')

def retainer(y0,y1,front):
    part=box((0,y0,K.HEIGHT-32),(255,y1,K.HEIGHT))
    part+=box((5,y0,-7.3),(22,y1,K.HEIGHT-32))
    part+=box((5,y0,-7.3),(255,y1,2.2))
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
asset('P05','rear_return_track','뒤 복귀 레일',retainer(317.5,319.5,False),1)
place('P05','S_REAR_RETAINER')

''' +s[b:]
s=s.replace("2*(K.SLATS-1), 'shutter'","K.SLATS-1, 'shutter'").replace("'중앙 맞댐 선단 슬랫', slat(True), 2","'오른쪽 닫힘 선단 슬랫', slat(True), 1").replace('4*(K.SLATS+1)','2*(K.SLATS+1)')
s=s.replace('cover = cylinder((0, 0, 0), 17,','cover = cylinder((0, 0, 0), 15.7,').replace('15*math.cos(a), -.1, 15*math.sin(a)','14*math.cos(a), -.1, 14*math.sin(a)')
a=s.index('shutters, sprockets, hinge_objects');b=s.index('for template in assets.values():',a)
s=s[:a]+'''shutters=[place('P07' if i==0 else 'P06',f'S_LEFT_SLAT_{i:02d}') for i in range(K.SLATS)]
hinge_objects=[]
pin_mesh=mesh_of(cylinder((0,2.25,0),.6,320,vertices=24))
for i in range(K.SLATS+1):
    pin=object_from_mesh(f'S_left_STEEL_PIN_{i:02d}',pin_mesh,'metal',False)
    pin['part']='diameter1.2 x320mm stainless hinge pin'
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
    rear=md.Manifold.cylinder(1,2.2,1.2,64).rotate((-90,0,0)).translate((x,317.5,z))+cylinder((x,318.4,z),1,4.1)
    for end,shape in [('FRONT',front),('REAR',rear)]:
        o=object_from_mesh(f'C_TRACK_{end}_M2_{i}',mesh_of(shape),'metal',False)
        o['thread_contact_with']=['S_CASE'];o['part']='M2x6 low head front / M2x5 countersunk rear'
for i,(x,y) in enumerate(bottom_screws):
    shape=md.Manifold.cylinder(1,2.2,1.2,64).translate((x,y,K.DUCT_BOTTOM))+cylinder((x,y,K.DUCT_BOTTOM+.9),1,5.1,axis='Z')
    o=object_from_mesh(f'C_BOTTOM_M2_{i}',mesh_of(shape),'metal',False)
    o['thread_contact_with']=['S_CASE'];o['part']='M2x6 countersunk bottom cover screw'
lock=bpy.data.objects.new('RIGHT_LOCK_RESERVED_8x36x20',None)
scene.collection.objects.link(lock)
lock.empty_display_type='CUBE';lock.location=(243,162,K.HEIGHT-19);lock.scale=(4,18,10)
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
        for wheel,y in zip(wheels,(2.25,319.75)):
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

''' +s[b:]
s=s.replace('R3_COMPACT_DIRECT_LIFT','R3_SINGLE_LEFT_FLOOR_RETURN').replace('r3_compact_direct_lift.blend','r3_single_left_floor_return.blend')
s=s.replace('BOTH CLOSED','SHUTTER CLOSED AT RIGHT').replace('OPENING INTO SIDE POCKETS','OPENING VIA LEFT TO FLOOR').replace('BOTH STORED INSIDE','SHUTTER STORED IN FLOOR').replace('CARGO FLOOR FLUSH Z128','CARGO FLOOR FLUSH Z120')
s=s.replace('Two opposed internally-stored articulated shutters; two added gearmotors; direct vertical 62 mm lift; only base and cargo floor','One articulated shutter through left wall into bottom duct; left upper and lower gearmotors; direct vertical lift; weighing retained')
s=s.replace("'revision':'R3-COMPACT-DIRECT-H128'","'revision':'R3-SINGLE-LEFT-FLOOR-RETURN-H129'")
s=s.replace("'outside_mm':[255,324,K.HEIGHT]","'outside_mm':[255,324,K.TOTAL_HEIGHT]")
s=s.replace("'height_reduction_from_previous_mm':140-K.HEIGHT","'height_reduction_from_previous_mm':140-K.TOTAL_HEIGHT")
s=s.replace("'shutter_count':2","'shutter_count':1")
s=s.replace("'slats_per_shutter':K.SLATS","'slats_per_shutter':K.SLATS,'bottom_duct_mm':9,'weighing_retained':True,'lock_mount_only':True,'datum_z_bottom_mm':K.DUCT_BOTTOM")
s=s.replace('with two motor-driven articulated shutters stored INSIDE its sides','with a single articulated shutter stored via the left wall in a bottom duct')
s=s.replace('direct vertical 62 mm lift','direct vertical 54 mm lift')
(root/'build_single.py').write_text(s,encoding='utf-8')
print('GENERATED build_single.py')
