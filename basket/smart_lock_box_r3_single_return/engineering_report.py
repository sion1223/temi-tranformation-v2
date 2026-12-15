"""Preliminary mass/force envelope, explicitly distinct from physical rating."""
import json,sys
from pathlib import Path
import bpy,numpy as np,trimesh
ROOT=Path(__file__).resolve().parent
sys.path.insert(0,str(ROOT))
import kinematics as K
bpy.ops.wm.open_mainfile(filepath=str(ROOT/'r3_single_left_floor_return.blend'))
scene=bpy.context.scene;scene.frame_set(1);bpy.context.view_layer.update()
records=[]
for o in scene.objects:
    if o.type!='MESH' or o.parent is None or o.parent.name!='DIRECT_LIFT_Z':continue
    o.data.calc_loop_triangles()
    mesh=trimesh.Trimesh([o.matrix_world@v.co for v in o.data.vertices],[t.vertices[:] for t in o.data.loop_triangles],process=True)
    density={'aluminium':.0027,'steel':.00785,'PC_sheet':.0012}.get(o.get('material'),.0027)
    mass=mesh.volume*density
    method='CAD volume x nominal density; threads not resolved'
    if o.name.startswith('C_LM6LUU_'):mass=15.;method='THK LM6L catalog mass, 15g'
    if o.name=='C_LOAD_CELL_L6D_3kg':mass=250.;method='250g conservative load-cell mass allowance; weigh delivered part'
    if o.name.startswith('C_LEAD_NUT_'):mass=4.;method='4g allowance for supplied POM nut'
    records.append({'object':o.name,'mass_g':float(mass),'cg_xyz_mm':mesh.center_mass.tolist(),'method':method})
# Include unmodelled washers, short cell screw heads, adhesive and cable loop.
records.append({'object':'MISC_MOVING_ALLOWANCE','mass_g':40.,'cg_xyz_mm':[130.75,161,40], 'method':'40g allowance; verify assembled mass'})
mass=sum(r['mass_g'] for r in records)/1000
cg=sum(np.array(r['cg_xyz_mm'])*r['mass_g'] for r in records)/(mass*1000)
g=9.80665
cases=[]
for px in (24,130.75,237.5):
    for py in (20,168.5,317):
        total=mass+1.2
        loaded=(cg*mass+np.array([px,py,K.TRAY_DOWN])*1.2)/total
        rear=total*g*(loaded[1]-16)/290;front=total*g-rear
        # Front/rear support reactions match pitch. Residual roll is taken
        # by four guides. Assume one guide can take 40% rather than 25%.
        residual=abs(total*g*loaded[0]-front*100-rear*161)
        bearing_eq=.402*residual*.4
        cases.append({'payload_xy_mm':[px,py],'reaction_front_N':front,'reaction_rear_N':rear,
                      'required_front_N':1.2*front+4,'required_rear_N':1.2*rear+4,
                      'residual_roll_moment_Nmm':residual,'worst_guide_equivalent_N':bearing_eq,
                      'static_bearing_ratio_529N':529/bearing_eq if bearing_eq else None})
required=max(max(c['required_front_N'],c['required_rear_N']) for c in cases)
available=39*.65
report={'payload_design_kg':1.2,'estimated_moving_dead_mass_kg':mass,'moving_dead_cg_xyz_mm':cg.tolist(),
        'initial_lift_speed_mm_s':1.,'nominal_up_time_seconds':K.LIFT,'thrust_curve_read_N_per_motor':39,
        'curve_conditions':'24V driver, 0.5A, 200 microstep setting as labelled on manufacturer curve; 1 mm/s',
        'engineering_derating_factor':.65,'available_derated_N_per_motor':available,
        'force_allowances':'1.2x gravity reaction plus assumed4N friction per drive',
        'worst_required_N_per_motor':required,'preliminary_force_ratio':available/required,
        'preliminary_force_check':bool(available>=required),'cases':cases,'mass_items':records,
        'sources':{'motor':'https://www.omc-stepperonline.com/nema-8-external-acme-linear-stepper-motor-0-5a-28-2mm-stack-screw-lead-1mm-0-03937-lead-length-100mm-8e11s0504sc5-100rs',
                   'curve':'https://www.stepperonline.ca/image/catalog/torque-curves/8E11S0504SC5-100RS_Thrust_Force_Curve.svg',
                   'bearing':'https://tech.thk.com/en/products/pdf_download.php?file=E_04_LinearBush.pdf'},
        'scope':'Preliminary static gravity/moment screening only. Catalog thrust is not guaranteed system thrust. Equal frame alignment, bounded load distribution and friction assumed. No FEA, printed mount proof, shock, wear, power-loss hold or motor synchronization qualification. Supplier load test must establish usable speed and capacity.'}
(ROOT/'validation/engineering.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
print('MOVING_KG',mass,'FORCE_REQUIRED',required,'AVAILABLE',available,'RATIO',available/required,flush=True)
