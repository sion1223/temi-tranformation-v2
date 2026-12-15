import bpy, json
from pathlib import Path
from mathutils import Vector
root=Path(__file__).resolve().parent
bpy.ops.wm.open_mainfile(filepath=str(root.parent/'smart_lock_box_r3_lift/smart_lock_box_r3_lift.blend'))
bpy.context.scene.frame_set(1)
bpy.context.view_layer.update()
out={}
for o in bpy.context.scene.objects:
    if o.name.startswith(('R3_cell_','R3_L6D','R3_single_')):
        v=[o.matrix_world @ Vector(p) for p in o.bound_box]
        out[o.name]=[[min(p[i] for p in v) for i in range(3)],[max(p[i] for p in v) for i in range(3)]]
print(json.dumps(out,indent=2))
(root/'sources/source_bounds.json').write_text(json.dumps(out,indent=2))
