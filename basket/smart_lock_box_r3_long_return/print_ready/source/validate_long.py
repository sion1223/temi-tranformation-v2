"""Validate delivered topology and evaluated rigid geometry, not physical load rating."""
import hashlib,itertools,json,sys
from pathlib import Path
import bpy,manifold3d as md,numpy as np,trimesh
ROOT=Path(__file__).resolve().parent
sys.path.insert(0,str(ROOT))
import kinematics as K
OUT=ROOT/'print_ready'
manifest=json.loads((OUT/'print_manifest.json').read_text(encoding='utf-8'))
source=ROOT.parent/'smart_lock_box_r3_lift/smart_lock_box_r3_lift.blend'
assert hashlib.sha256(source.read_bytes()).hexdigest()==manifest['source_sha256']
errors,collisions,inventory,cache=[],{},{},{}
for row in manifest['parts']:
    path=OUT/'STL_print'/row['file'];mesh=trimesh.load_mesh(path,process=True)
    assert hashlib.sha256(path.read_bytes()).hexdigest()==row['sha256']
    assert mesh.is_watertight and mesh.is_winding_consistent and mesh.volume>0
    assert len(mesh.split(only_watertight=False))==1
    assert np.allclose(mesh.extents,row['dimensions_mm'],atol=1e-4)
    assert np.allclose(mesh.bounds[0],0,atol=1e-5)
bpy.ops.wm.open_mainfile(filepath=str(ROOT/'r3_long_axis_floor_return.blend'))
scene=bpy.context.scene
objects=[o for o in scene.objects if o.type=='MESH']
names=[o.name for o in objects]
printed=[o for o in objects if o.get('print_id')]
assert len(printed)==sum(r['quantity'] for r in manifest['parts'])
assert len([n for n in names if n.startswith('C_DIRECT_MOTOR_')])==2
assert len([n for n in names if n.startswith('C_LM6LUU_')])==4
assert len([n for n in names if 'MOTOR_POLOLU_3046' in n])==2
assert not manifest['weighing_retained'] and manifest['actuator_count']==4
assert all(not any(bad in n for bad in ('GUARD_DECK','PQ12','SLIDER','ramp','pedestal','LOAD_CELL','CELL_FIXED','CELL_LOADED','overload_stop','moving_guard')) for n in names)
def local_data(obj):
    key=obj.data.as_pointer()
    if key not in cache:
        obj.data.calc_loop_triangles()
        mesh=trimesh.Trimesh([v.co[:] for v in obj.data.vertices],[t.vertices[:] for t in obj.data.loop_triangles],process=True)
        solid=md.Manifold(md.Mesh(np.asarray(mesh.vertices,np.float32),np.asarray(mesh.faces,np.uint32))) if mesh.is_watertight else None
        if solid is not None and solid.status()!=md.Error.NoError: solid=None
        cache[key]=(mesh,solid)
    return cache[key]
def evaluated(obj):
    matrix=np.array(obj.evaluated_get(bpy.context.evaluated_depsgraph_get()).matrix_world)
    mesh,solid=local_data(obj)
    return mesh.vertices@matrix[:3,:3].T+matrix[:3,3], solid.transform(matrix[:3]) if solid is not None else None
for obj in objects:
    mesh,solid=local_data(obj)
    inventory[obj.name]={'kind':obj.get('kind'),'print_id':obj.get('print_id'),'closed':solid is not None,'components':len(mesh.split(only_watertight=False))}
    if solid is None: errors.append(['not closed',obj.name])
    if obj.get('kind')=='fabrication' and len(mesh.split(only_watertight=False))!=1: errors.append(['fabrication not connected',obj.name])
moving_names=set(manifest['lift']['moving_objects'])
dynamic=np.array([n in moving_names or any(s in n for s in ('_SLAT_','_ROLLER_','_STEEL_PIN_','_DRIVE_WHEEL','C_LEAD_SCREW_','_MITER_ENVELOPE','_MOTOR_D_SHAFT','_MOTOR_BRASS_REDUCER','_OUTPUT_STEEL_SHAFT')) for n in names])
excluded={}
for i,j in itertools.combinations(range(len(objects)),2):
    a,b=objects[i],objects[j];why=None
    if a.get('gear_envelope') and b.get('gear_envelope') and a.name.split('_')[1]==b.name.split('_')[1]: why='purchased meshing miter gear clearance envelopes, teeth omitted'
    for shaft,mate in ((a,b),(b,a)):
        if shaft.name.endswith('_MOTOR_D_SHAFT') and shaft.name.split('_')[1]==mate.name.split('_')[1] and any(mate.name.endswith(s) for s in ('_INPUT_MITER_ENVELOPE','_MOTOR_BRASS_REDUCER')):why='lid motor shaft in input hub and reducing sleeve'
    if b.name in a.get('thread_contact_with',[]) or a.name in b.get('thread_contact_with',[]): why='specified screw thread within pilot hole'
    if a.get('intentional_mating')=='cell_fasteners' and b.get('intentional_mating')=='cell_fasteners': why='original tapped load cell thread envelope'
    if why: excluded[(i,j)]=why
quick='--quick' in sys.argv
collision_frames={1,44,72,90,108,150,168,216,240} if quick else set(range(1,241))
minimum_storage_z,minimum_engagement,max_pitch_error=1000,100,0
samples=[]
electronics=md.Manifold.cube((116,150,20)).translate((69,90,6))
for frame in range(1,241):
    scene.frame_set(frame);bpy.context.view_layer.update()
    feed=K.travel_at(frame);height=K.lift_at(frame)
    if height>.001 and feed<K.TRAVEL-1e-6: errors.append([frame,'lift before lid fully stored'])
    if abs(scene.objects['DIRECT_LIFT_Z'].location.z-height)>.001: errors.append([frame,'direct lift rig mismatch'])
    v=evaluated(scene.objects['C_CARGO_TRAY'])[0]
    low,high=v.min(axis=0),v.max(axis=0)
    if not np.allclose(low,(7,24,K.TRAY_DOWN-3+height),atol=.001) or not np.allclose(high,(235,306.5,K.TRAY_DOWN+height),atol=.001): errors.append([frame,'tray bounds',low.tolist(),high.tolist()])
    for side in ('left',):
        points,distances=K.hinges(feed,side)
        max_pitch_error=max(max_pitch_error,float(abs(np.linalg.norm(np.diff(points,axis=0),axis=1)-K.PITCH).max()))
        engaged=sum(K.STRAIGHT<s<K.STRAIGHT+K.ARC for s in distances)
        minimum_engagement=min(minimum_engagement,engaged)
        if engaged<2: errors.append([frame,side,'drive engagement below 2 rollers'])
        slats=[scene.objects[f'S_{side.upper()}_SLAT_{i:02d}'] for i in range(K.SLATS)]
        vertices=np.concatenate([evaluated(o)[0] for o in slats]);lo,hi=vertices.min(axis=0),vertices.max(axis=0)
        minimum_storage_z=min(minimum_storage_z,float(lo[2]))
        if (lo<[-.001,-.001,K.DUCT_BOTTOM-.001]).any() or (hi>[255.001,324.001,K.HEIGHT+.001]).any(): errors.append([frame,side,'outside case',lo.tolist(),hi.tolist()])
        above=vertices[vertices[:,2]>=K.TRAY_DOWN-3]
        if feed==K.TRAVEL and len(above) and above[:,1].max()>=24:errors.append([frame,'aperture obstructed above the cargo floor'])
        lower_engaged=sum(K.LOWER_START<s<K.BOTTOM_START for s in distances)
        if feed==K.TRAVEL and lower_engaged<2:errors.append([frame,'lower drive must stay engaged when fully open'])
        if frame in (1,44,72,108,168,216,240):
            print('LOWER_DRIVE',frame,'engaged',lower_engaged,flush=True)
        if frame in (1,44,72,108,168,216,240): samples.append({'frame':frame,'side':side,'feed_mm':feed,'lift_mm':height,'engaged_rollers':engaged,'bounds_mm':[lo.tolist(),hi.tolist()]})
    if frame not in collision_frames: continue
    data=[evaluated(o) for o in objects]
    bounds=np.array([[v.min(axis=0),v.max(axis=0)] for v,s in data])
    overlap=np.minimum(bounds[:,None,1,:],bounds[None,:,1,:])-np.maximum(bounds[:,None,0,:],bounds[None,:,0,:])
    candidate=np.triu(np.all(overlap>.002,axis=2),1)
    if frame!=1: candidate &= dynamic[:,None]|dynamic[None,:]
    for i,j in zip(*np.nonzero(candidate)):
        if (i,j) in excluded: continue
        sa,sb=data[i][1],data[j][1]
        if sa is None or sb is None: errors.append([frame,'missing solid',names[i],names[j]]);continue
        volume=(sa^sb).volume()
        if volume>.01:
            entry=collisions.setdefault('|'.join((names[i],names[j])),{'max_overlap_mm3':0,'frames':[]})
            entry['max_overlap_mm3']=max(entry['max_overlap_mm3'],volume);entry['frames'].append(frame)
    for name in moving_names:
        i=names.index(name)
        if np.any(np.minimum(bounds[i,1],(185,240,26))-np.maximum(bounds[i,0],(69,90,6))<.002):continue
        volume=(data[i][1]^electronics).volume()
        if volume>.01: errors.append([frame,'moving part in reserved electronics',name,volume])
    if frame in (1,44,72,90,108,132,150,168,192,216,240): print('CHECKED_FRAME',frame,'collision_pairs',len(collisions),flush=True)
result={'pass':not errors and not collisions,'stl_types':len(manifest['parts']),'printed_piece_count':len(printed),
        'animation_frames_checked':240,'solid_collision_frames_checked':sorted(collision_frames),
        'solid_intersection_threshold_mm3':.01,'source_sha256_unchanged':True,
        'max_hinge_pitch_error_mm':max_pitch_error,'minimum_drive_rollers_engaged':minimum_engagement,
        'minimum_shutter_z_mm':minimum_storage_z,'shutter_to_duct_bottom_gap_mm':minimum_storage_z-(-7.5),
        'outside_mm':[255,324,K.TOTAL_HEIGHT],'assembly_datum_bottom_z_mm':K.DUCT_BOTTOM,'shutter_count':1,'storage_path':'roof -> left upper wheel -> left lower wheel -> under-floor duct','tray_down_z_mm':K.TRAY_DOWN,'tray_up_z_mm':K.HEIGHT,
        'lift_travel_mm':K.LIFT,'closed_cargo_height_mm':K.TOP-1.9-K.TRAY_DOWN,'cargo_and_equipment_floors':2,'separate_return_duct_cover':True,'weighing_retained':False,'pressure_sensing':False,'actuator_count':4,'feed_axis_world':'Y / 324mm long side','lock_mount_only':True,
        'electronics_reserved_bounds_mm':[[69,90,6],[185,240,26]],'payload_design_kg':1.2,
        'errors':errors,'unexpected_solid_intersections':collisions,'samples':samples,'inventory':inventory,
        'excluded_mating_pairs':[{'a':names[i],'b':names[j],'reason':why} for (i,j),why in excluded.items()],
        'physical_tested':False,'scope':'All rigid solids at 240 integer frames (9 in quick mode), including new drive fastener heads. Thread/pilot mating and inherited purchased lid miter-gear/shaft mating envelopes excluded as individually listed. Does not validate continuous subframe motion, load deflection, strength, printed tolerances, friction, gear tooth contact, wires, end sensors or powered controller.'}
path=ROOT/'validation'/('geometry_quick.json' if quick else 'geometry.json')
path.write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
print(json.dumps({k:v for k,v in result.items() if k not in ('inventory','samples','excluded_mating_pairs','solid_collision_frames_checked')},ensure_ascii=False,indent=2),flush=True)
assert result['pass'],'Inspect validation report'
