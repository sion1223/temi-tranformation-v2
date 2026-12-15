"""Raise the R3 weighing stack without changing its 27 mm lift mechanism."""
import json
from pathlib import Path
import bpy
from mathutils import Matrix

def apply_flush_lift(scene, root, height, box, cylinder, mesh_of):
    raise_mm = height-108.0
    translated = ['R3_single_weighing_tray', 'R3_L6D_3kg_envelope',
                  'R3_cell_loaded_spacer', 'R3_cell_loaded_M6', 'R3_cell_loaded_M6.001']
    translated += [o.name for o in scene.objects if o.name.startswith('L_moving_skirt_')]
    for name in translated:
        scene.objects[name].location.z += raise_mm
        scene.objects[name]['stack_raise_mm'] = raise_mm

    def replace(name, solid):
        obj = scene.objects[name]
        mesh = mesh_of(solid)
        data = bpy.data.meshes.new(name+'_flush_height')
        data.from_pydata(mesh.vertices.tolist(), [], mesh.faces.tolist())
        data.update()
        for material in obj.data.materials:
            data.materials.append(material)
        obj.data = data
        obj.matrix_world = Matrix.Identity(4)
        obj['stack_raise_mm'] = raise_mm
        return mesh

    pedestal = box((112.75, 42, 37), (148.75, 67, 44+raise_mm))
    for x in (123.25, 138.25):
        pedestal -= cylinder((x, 54, 36), 3.2, 10+raise_mm, axis='Z')
        replace('L_cell_fixed_M6_'+str(x), cylinder((x, 54, 34), 3, 22+raise_mm, axis='Z'))
    mesh = replace('L_cell_fixed_pedestal', pedestal)
    for x in (80, 198):
        for y in (44, 284):
            replace(f'L_overload_stop_{x}_{y}', cylinder((x, y, 37), 2, 40.2+raise_mm, axis='Z'))
    scene.objects['L_cell_fixed_pedestal']['fabrication'] = '6061 aluminium, new 36 x 25 x (7+raise) mm pedestal; two 6.4 mm bores'
    path = Path(root) / 'print_ready/reference/metal_fabrication'
    path.mkdir(parents=True, exist_ok=True)
    mesh.apply_translation(-mesh.bounds[0])
    mesh.export(path / 'M01_raised_load_cell_pedestal_DO_NOT_PLASTIC_PRINT.stl')
    report = {'tray_down_z_mm': 81+raise_mm, 'tray_up_z_mm': height,
              'stroke_mm': 27, 'weighing_stack_raise_mm': raise_mm,
              'pedestal_dimensions_mm': [36, 25, 7+raise_mm],
              'pedestal_hole_diameter_mm': 6.4, 'pedestal_hole_pitch_mm': 15,
              'overload_stop_length_mm': 40.2+raise_mm, 'overload_stop_to_tray_gap_mm': .8,
              'fixed_cell_bolt_effective_length_mm': 22+raise_mm,
              'moved_names': translated,
              'scope': 'New metal spacer, longer metal stop rods and longer fixed-end fasteners are required. Load cell and guided cradle remain separate from the weighed tray.'}
    (path / 'FABRICATION.json').write_text(json.dumps(report, ensure_ascii=False, indent=2)+'\n', encoding='utf-8')
    return report
