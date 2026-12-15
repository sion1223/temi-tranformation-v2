"""Render the actual articulated CAD meshes, including internal storage."""
import json
import math
import sys
from pathlib import Path

import bpy
import manifold3d as md
import numpy as np
import trimesh
from mathutils import Vector
from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parent
OUT = ROOT / 'print_ready'
PREVIEW = OUT / 'preview'
PREVIEW.mkdir(exist_ok=True)
manifest = json.loads((OUT / 'print_manifest.json').read_text(encoding='utf-8'))
bpy.ops.wm.open_mainfile(filepath=str(ROOT / 'r3_long_axis_floor_return.blend'))
scene = bpy.context.scene
for obj in list(scene.objects):
    if obj.type in ('CAMERA', 'LIGHT'):
        bpy.data.objects.remove(obj, do_unlink=True)
    elif obj.type == 'MESH':
        obj.hide_render = False
        if not obj.name.startswith('S_'):
            obj.data.materials.clear()
            obj.data.materials.append(bpy.data.materials['S_metal'])
scene.render.engine = 'CYCLES'
scene.cycles.samples = 12
scene.cycles.use_denoising = True
scene.render.threads_mode = 'FIXED'
scene.render.threads = 8
scene.render.resolution_x, scene.render.resolution_y = 1400, 1100
scene.render.resolution_percentage = 100
scene.render.image_settings.file_format = 'PNG'
scene.view_settings.view_transform = 'AgX'
scene.world = bpy.data.worlds.new('Studio')
scene.world.use_nodes = True
scene.world.node_tree.nodes['Background'].inputs['Color'].default_value = (.86, .91, .94, 1)
scene.world.node_tree.nodes['Background'].inputs['Strength'].default_value = .8
target = Vector((127.5, 162, 56))
for name, loc, energy, size in [('Key', (200, -300, 1100), 4500000, 600),
                                 ('Fill', (-450, 400, 700), 3500000, 650),
                                 ('Rim', (800, 650, 950), 4000000, 550)]:
    data = bpy.data.lights.new(name, 'AREA')
    data.energy, data.size = energy, size
    obj = bpy.data.objects.new(name, data)
    scene.collection.objects.link(obj)
    obj.location = loc
    obj.rotation_euler = (target-obj.location).to_track_quat('-Z', 'Y').to_euler()
camera_data = bpy.data.cameras.new('Assembly camera')
camera_data.type = 'ORTHO'
camera_data.ortho_scale, camera_data.clip_end = 470, 20000
camera = bpy.data.objects.new('Assembly camera', camera_data)
scene.collection.objects.link(camera)
scene.camera = camera
camera.location = (620, -670, 560)
camera.rotation_euler = (target-camera.location).to_track_quat('-Z', 'Y').to_euler()

def render(frame, filename):
    scene.frame_set(frame)
    bpy.context.view_layer.update()
    scene.render.filepath = str(PREVIEW / filename)
    bpy.ops.render.render(write_still=True)
    print('RENDERED', filename, flush=True)

render(1, '01_closed.png')
render(72,'06_open_floor_down.png')
render(108, '02_open_lift_up.png')

# Cutaway is a display-only section of the case, not an alternative print STL.
case = scene.objects['S_CASE']
original_data = case.data
case.data.calc_loop_triangles()
mesh = trimesh.Trimesh([v.co[:] for v in case.data.vertices], [t.vertices[:] for t in case.data.loop_triangles], process=True)
solid = md.Manifold(md.Mesh(np.array(mesh.vertices, np.float32), np.array(mesh.faces, np.uint32)))
solid ^= md.Manifold.cube((400, 300, 220)).translate((-10, 45, -10))
data = solid.to_mesh()
cut_mesh = bpy.data.meshes.new('DISPLAY_ONLY_FRONT_SECTION')
cut_mesh.from_pydata(np.array(data.vert_properties)[:, :3].tolist(), [], np.array(data.tri_verts).tolist())
cut_mesh.materials.append(bpy.data.materials['S_body'])
case.data = cut_mesh
hidden = []
for obj in scene.objects:
    if obj.get('print_id') in {'P02', 'P04', 'P10'} or obj.name.startswith('C_TRACK_FRONT_'):
        obj.hide_render = True
        hidden.append(obj)
camera.location = (1050, -160, 270)
camera.rotation_euler = (target-camera.location).to_track_quat('-Z', 'Y').to_euler()
camera_data.ortho_scale = 410
render(1, '03_cutaway_closed.png')
render(108, '04_cutaway_stored.png')

# Motion preview uses the same evaluated meshes; the front section exposes
# the inward turn so that the storage mechanism can be inspected.
scene.render.engine = 'BLENDER_WORKBENCH'
scene.display.shading.light = 'STUDIO'
scene.display.shading.color_type = 'MATERIAL'
scene.display.shading.show_shadows = True
scene.display.shading.show_cavity = True
scene.display.shading.cavity_type = 'BOTH'
scene.display.shading.background_type = 'WORLD'
scene.world.color = (.92, .94, .95)
scene.render.resolution_x, scene.render.resolution_y = 760, 600
frames = [1, 16, 24, 32, 40, 48, 56, 64, 72, 90, 108, 132, 150, 168, 192, 200, 208, 216, 224, 232, 240]
gif_frames, durations = [], []
font = ImageFont.truetype('C:/Windows/Fonts/malgun.ttf', 22)
small = ImageFont.truetype('C:/Windows/Fonts/malgun.ttf', 15)
temp = ROOT / 'preview' / 'animation_frames'
temp.mkdir(exist_ok=True)
for frame in frames:
    scene.frame_set(frame)
    scene.render.filepath = str(temp / f'{frame:03}.png')
    bpy.ops.render.render(write_still=True)
    im = Image.open(scene.render.filepath).convert('RGB')
    draw = ImageDraw.Draw(im)
    draw.rectangle((0, 0, 760, 78), fill='#f4f7f8')
    state = '닫힘 · 긴 방향으로 움직이는 분절 덮개' if frame <= 16 or frame == 240 else '324 mm 긴 방향 → 벽 아래 → 바닥 통로' if frame < 72 else '바닥 수납 완료 → 적재판 상단까지 상승' if frame <= 132 else '적재판 하강 · 덮개 대기' if frame <= 192 else '바닥 통로 → 벽 위 → 긴 방향으로 닫힘'
    draw.text((22, 12), state, font=font, fill='#1b3743')
    draw.text((22, 46), '구조 확인용 절개 화면 / 동작 시뮬레이션 · 실물 구동 시험 전', font=small, fill='#496573')
    gif_frames.append(im)
    durations.append(1100 if frame in (1, 72, 108, 168, 240) else 220)
gif_frames[0].save(PREVIEW / '05_internal_motion.gif', save_all=True, append_images=gif_frames[1:], duration=durations, loop=0)

# A labelled overview of four actual render states.
canvas = Image.new('RGB', (1600, 1420), '#f1f5f6')
draw = ImageDraw.Draw(canvas)
title_font = ImageFont.truetype('C:/Windows/Fonts/malgunbd.ttf', 36)
label_font = ImageFont.truetype('C:/Windows/Fonts/malgunbd.ttf', 25)
caption_font = ImageFont.truetype('C:/Windows/Fonts/malgun.ttf', 20)
draw.text((44, 28), 'R3 LIFT · 긴 방향으로 열려 바닥에 수납되는 덮개', font=title_font, fill='#183c49')
draw.text((44, 85), '255 × 324 × 121 mm  |  센서·계량부 제거 · 승강 50 mm · 모터 총 4개', font=caption_font, fill='#466575')
for index, (file, label) in enumerate([('01_closed.png', '01  닫힘 · 반대편 수동 잠금 체결부'),
                                       ('02_open_lift_up.png', '02  열림 · 적재판이 상자 윗면과 일치'),
                                       ('03_cutaway_closed.png', '03  절개 · 한쪽 위·아래 구동부'),
                                       ('04_cutaway_stored.png', '04  절개 · 긴 방향으로 바닥에 수납')]):
    x, y = 30+(index%2)*785, 142+(index//2)*625
    im = Image.open(PREVIEW / file).convert('RGB')
    im.thumbnail((755, 565))
    canvas.paste(im, (x+(755-im.width)//2, y+40))
    draw.text((x+14, y), label, font=label_font, fill='#234b59')
draw.text((44, 1380), '실제 STL 형상 기반 CAD 미리보기 · 절개 이미지는 설명용이며 출력 형상과 구분됩니다.', font=caption_font, fill='#506872')
canvas.save(PREVIEW / '00_overview.png')
print('PREVIEWS_COMPLETE', flush=True)
