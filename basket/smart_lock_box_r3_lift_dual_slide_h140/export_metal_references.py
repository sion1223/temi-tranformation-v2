"""Export changed metal parts as separate manufacturing references, not prints."""
import hashlib
import json
from pathlib import Path
import bpy
import numpy as np
import trimesh

ROOT = Path(__file__).resolve().parent
OUT = ROOT / 'print_ready/reference/metal_fabrication'
bpy.ops.wm.open_mainfile(filepath=str(ROOT / 'r3_lift_dual_internal_slide.blend'))
bpy.context.scene.frame_set(1)
bpy.context.view_layer.update()
parts = [
    ('M01', 'raised_load_cell_pedestal', 'L_cell_fixed_pedestal', 1, 'Aluminium 6061; two 6.4 mm bores. New pedestal height 39 mm.'),
    ('M02', 'weighing_tray', 'R3_single_weighing_tray', 1, 'Aluminium tray 213.5 x 297 x 3 mm; retain the modelled loaded-end holes.'),
    ('M03', 'overload_stop', 'L_overload_stop_80_44', 4, 'Steel stop rod, nominal diameter 4 x 72.2 mm. Set 0.8 mm gap below the lowered tray.'),
    ('M04', 'output_D_shaft', 'S_left_OUTPUT_STEEL_SHAFT', 2, 'Steel diameter 4 x 18 mm; D-flat depth 0.4 mm. Finish bearing surface to bearing supplier fit.'),
    ('M05', 'motor_reducing_sleeve', 'S_left_MOTOR_BRASS_REDUCER', 2, 'Brass sleeve OD 3.98, ID 3.02 x 4.5 mm; diameter 2.1 mm radial screw passage, 1.5 mm from hub end.'),
    ('M06', 'moving_front_skirt', 'L_moving_skirt_front', 1, '0.8 mm PC/PET sheet guard relocated with raised tray; use assembly position from Blender.'),
    ('M07', 'moving_left_skirt', 'L_moving_skirt_left', 1, '0.8 mm PC/PET sheet guard shortened at front to Y=20 mm.'),
    ('M08', 'moving_right_skirt', 'L_moving_skirt_right', 1, '0.8 mm PC/PET sheet guard shortened at front to Y=20 mm.'),
]
rows = []
for ident, label, name, qty, note in parts:
    obj = bpy.data.objects[name].evaluated_get(bpy.context.evaluated_depsgraph_get())
    mesh_data = obj.to_mesh()
    mesh_data.calc_loop_triangles()
    # Local part axes retain the mechanical features. Assembly matrices are
    # provided separately, so these references need not be printed in place.
    mesh = trimesh.Trimesh([v.co[:] for v in mesh_data.vertices], [t.vertices[:] for t in mesh_data.loop_triangles], process=True)
    assert mesh.is_watertight and mesh.is_winding_consistent and mesh.volume > 0
    low = mesh.bounds[0].copy()
    mesh.apply_translation(-low)
    name_stl = f'{ident}_{label}_DO_NOT_PLASTIC_PRINT.stl'
    path = OUT / name_stl
    mesh.export(path)
    transform = np.array(obj.matrix_world)
    transform[:3, 3] += transform[:3, :3] @ low
    rows.append({'id': ident, 'file': name_stl, 'quantity': qty, 'object': name,
                 'dimensions_mm': mesh.extents.tolist(), 'note': note,
                 'reference_to_assembly_down_mm': transform.tolist(),
                 'sha256': hashlib.sha256(path.read_bytes()).hexdigest()})
    obj.to_mesh_clear()
report = json.loads((OUT / 'FABRICATION.json').read_text(encoding='utf-8'))
report['metal_reference_parts'] = rows
report['tray_xy_bounds_mm'] = [[24, 20], [237.5, 317]]
report['tray_size_mm'] = [213.5, 297, 3]
report['pedestal_hole_centres_from_min_xy_mm'] = [[10.5, 12], [25.5, 12]]
report['pedestal_quantity'] = 1
report['overload_stop_quantity'] = 4
report['fixed_cell_bolt_quantity'] = 2
(OUT / 'FABRICATION.json').write_text(json.dumps(report, ensure_ascii=False, indent=2)+'\n', encoding='utf-8')
(OUT / 'READ_FIRST.txt').write_text('금속 가공·조립 참고 형상입니다. STL_print의 133개 플라스틱 출력 목록에 포함하지 마세요.\n치수 단위 mm. 가공 공차·탭·체결 끝단은 README_업체전달서.md와 실물 부품에 맞춰 마감하세요.\nM01 새 받침대, M02 적재판, M03 긴 스토퍼, M04 출력축, M05 변환 슬리브, M06~08 이동 스커트.\nM03은 완성 길이·공간 형상이며 하단 체결 상세는 기존 R3 스토퍼 체결 방식과 대조해야 합니다.\n', encoding='utf-8')
print('METAL_REFERENCES', len(rows), flush=True)
