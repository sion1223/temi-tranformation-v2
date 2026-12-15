"""One-time migration of the existing shutter builder into the direct lift."""
from pathlib import Path
root=Path(__file__).resolve().parent
old=(root.parent/'smart_lock_box_r3_lift_dual_slide_h140/build_dual_slide.py').read_text(encoding='utf-8')
header=old[:old.index('bpy.ops.wm.open_mainfile')]
header=header.replace('from lift_flush import apply_flush_lift','import direct_lift as L')
header=header.replace('(x-radius, y0, 8)', '(x-radius, y0, K.BASE+.2)')
setup='''bpy.ops.wm.open_mainfile(filepath=str(SOURCE))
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
'''
helpers=old[old.index("PRINT = bpy.data.collections.new"):old.index('# Rebuild the walls')]
body='''# Two floors: enclosure base and one moving cargo tray.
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
for x in (29,229):
    body+=box((x-4,5.5,49),(x+4,15,53))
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
        for x,z in bolt_points:
            part-=md.Manifold.cylinder(1,2.2,1.2,64).rotate((-90,0,0)).translate((x,y0,z))
    for delta in ((0,0,0),(.15,0,0),(-.15,0,0),(0,.15,0),(0,-.15,0),(0,0,.15),(0,0,-.15)):
        part-=body.translate(delta)
    return part
asset('P04','front_track_retainer','앞 덮개 가이드·모터 고정판',retainer(6,9,True),1)
place('P04','S_FRONT_RETAINER')
asset('P05','rear_track_retainer','뒤 덮개 가이드',retainer(317.5,319.5,False),1)
place('P05','S_REAR_RETAINER')
'''
shutters=old[old.index('def slat('):old.index('# Animate all hinged links')]
install='''lift,lead_rotors,lift_report=L.install(ROOT,scene,K,original,box,cylinder,mesh_of,object_from_mesh,asset,place)
'''
animation=old[old.index('# Animate all hinged links'):old.index('for template in assets.values():')]
animation=animation.replace('    progress = K.travel_at(frame)','''    progress = K.travel_at(frame)
    lift.location.z = K.lift_at(frame)
    lift.keyframe_insert('location',frame=frame)
    for rotor in lead_rotors:
        rotor.rotation_euler.z=2*math.pi*K.lift_at(frame)
        rotor.keyframe_insert('rotation_euler',frame=frame)''')
tail=old[old.index('for template in assets.values():'):old.index("report = {'revision'")]
tail=tail.replace("'R3 FLOOR UP 27 mm'", "'CARGO FLOOR FLUSH Z128'")
tail=tail.replace("'R3 FLOOR", "'DIRECT FLOOR")
tail=tail.replace('r3_lift_dual_internal_slide.blend','r3_compact_direct_lift.blend')
tail=tail.replace('original R3 27 mm lift','direct vertical 62 mm lift; only base and cargo floor')
tail=tail.replace('600','560')
report='''report={'revision':'R3-COMPACT-DIRECT-H128','source_sha256':source_sha,'previous_height_mm':140,
        'outside_mm':[255,324,K.HEIGHT],'height_reduction_from_previous_mm':140-K.HEIGHT,
        'payload_design_kg':1.2,'unit':'mm','parts':rows,'shutter_count':2,
        'slats_per_shutter':K.SLATS,'slat_pitch_mm':K.PITCH,'sprocket_teeth':K.TEETH,
        'nominal_guide_feed_mm':K.TRAVEL,'floor_count':2,'new_lift_motor_count':2,'lid_motor_count':2,
        'lift':lift_report,'motion_samples':motion_rows,'removed_original_objects':deleted,
        'guide_retainer_bolt_centres_xz_mm':bolt_points,
        'physical_print_tested':False,'powered_motion_tested':False}
(OUT/'print_manifest.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\\n',encoding='utf-8')
with (OUT/'PRINT_LIST.csv').open('w',newline='',encoding='utf-8-sig') as handle:
    writer=csv.writer(handle);writer.writerow(['ID','STL','부품명','수량','X_mm','Y_mm','Z_mm','체적_cm3'])
    for row in rows:
        writer.writerow([row['id'],row['file'],row['name_ko'],row['quantity'],*row['dimensions_mm'],row['volume_mm3']/1000])
assert hashlib.sha256(SOURCE.read_bytes()).hexdigest()==source_sha
print('BUILD_COMPLETE',len(rows),'STL types',sum(r['quantity'] for r in rows),'printed pieces',flush=True)
'''
(root/'build_compact.py').write_text(header+setup+helpers+body+shutters+install+animation+tail+report,encoding='utf-8')
print('GENERATED build_compact.py')
