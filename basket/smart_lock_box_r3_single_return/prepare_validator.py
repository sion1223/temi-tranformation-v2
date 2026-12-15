from pathlib import Path
root=Path(__file__).resolve().parent
s=(root/'validate_compact.py').read_text(encoding='utf-8')
s=s.replace('r3_compact_direct_lift.blend','r3_single_left_floor_return.blend').replace('DIRECT_LIFT_Z_62mm','DIRECT_LIFT_Z')
s=s.replace("for side in ('left','right'):","for side in ('left',):")
s=s.replace('K.BASE-.001','K.DUCT_BOTTOM-.001')
s=s.replace("if feed==K.TRAVEL and ((side=='left' and hi[0]>=24) or (side=='right' and lo[0]<=237.5)): errors.append([frame,side,'aperture obstructed'])", """above=vertices[vertices[:,2]>=K.TRAY_DOWN-3]
        if feed==K.TRAVEL and len(above) and above[:,0].max()>=24:errors.append([frame,'aperture obstructed above the cargo floor'])
        lower_engaged=sum(K.LOWER_START<s<K.BOTTOM_START for s in distances)
        if feed==K.TRAVEL and lower_engaged<2:errors.append([frame,'lower drive must stay engaged when fully open'])
        if frame in (1,44,72,108,168,216,240):
            print('LOWER_DRIVE',frame,'engaged',lower_engaged,flush=True)""")
s=s.replace("'shutter_to_base_gap_mm':minimum_storage_z-K.BASE", "'shutter_to_duct_bottom_gap_mm':minimum_storage_z-(-7.5)")
s=s.replace("'outside_mm':[255,324,K.HEIGHT]", "'outside_mm':[255,324,K.TOTAL_HEIGHT],'assembly_datum_bottom_z_mm':K.DUCT_BOTTOM,'shutter_count':1,'storage_path':'roof -> left upper wheel -> left lower wheel -> under-floor duct'")
s=s.replace("'floor_count':2", "'cargo_and_equipment_floors':2,'separate_return_duct_cover':True,'weighing_retained':True,'lock_mount_only':True")
(root/'validate_single.py').write_text(s,encoding='utf-8')
