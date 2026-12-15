"""Render delivered print meshes, then make the self-contained supplier kit."""
import csv
import hashlib
import html
import json
import math
import shutil
import sys
import zipfile
from pathlib import Path

import bpy
from mathutils import Vector

ROOT = Path(__file__).resolve().parent
OUT = ROOT / 'print_ready_supplier'
report = json.loads((OUT / 'print_manifest.json').read_text(encoding='utf-8'))
rows = report['parts']
bpy.ops.wm.open_mainfile(filepath=str(OUT / 'r3_lift_printed_parts_only.blend'))
ink = bpy.data.materials.new('Readable_dimension_labels')
ink.diffuse_color = (.012, .025, .035, 1)
ink.use_nodes = True
ink.node_tree.nodes['Principled BSDF'].inputs['Base Color'].default_value = (.012, .025, .035, 1)
for obj in bpy.data.scenes['INDIVIDUAL_PARTS_FULL_SIZE'].objects:
    if obj.type == 'FONT':
        obj.data.materials.clear()
        obj.data.materials.append(ink)


def render(scene_name, filename, position, target, size=(1440, 1080), visible_ids=None):
    sc = bpy.data.scenes[scene_name]
    bpy.context.window.scene = sc
    sc.render.engine = 'CYCLES'
    sc.cycles.samples = 16
    sc.cycles.use_denoising = True
    sc.cycles.device = 'CPU'
    sc.render.threads_mode = 'FIXED'
    sc.render.threads = 8
    sc.render.resolution_x, sc.render.resolution_y = size
    sc.render.resolution_percentage = 100
    sc.render.image_settings.file_format = 'PNG'
    sc.view_settings.view_transform = 'AgX'
    sc.world = bpy.data.worlds.new(scene_name + '_studio')
    sc.world.use_nodes = True
    bg = sc.world.node_tree.nodes['Background']
    bg.inputs['Color'].default_value = (.82, .88, .94, 1)
    bg.inputs['Strength'].default_value = .8
    for obj in sc.objects:
        if obj.type == 'MESH':
            obj.hide_render = visible_ids is not None and obj.get('print_id') not in visible_ids
    for name, loc, energy, diameter in [
        ('key', (250, -350, 1100), 5000000, 550),
        ('fill', (-450, 300, 850), 3000000, 650),
        ('rim', (900, 850, 1000), 4500000, 500),
    ]:
        data = bpy.data.lights.new(scene_name + name, 'AREA')
        data.energy, data.size = energy, diameter
        obj = bpy.data.objects.new(data.name, data)
        sc.collection.objects.link(obj)
        obj.location = loc
        obj.rotation_euler = (Vector(target) - obj.location).to_track_quat('-Z', 'Y').to_euler()
    data = bpy.data.cameras.new(scene_name + '_camera')
    data.type, data.clip_end = 'ORTHO', 20000
    cam = bpy.data.objects.new(data.name, data)
    sc.collection.objects.link(cam)
    cam.location = position
    cam.rotation_euler = (Vector(target) - cam.location).to_track_quat('-Z', 'Y').to_euler()
    sc.camera = cam
    bpy.context.view_layer.update()
    rotation = cam.rotation_euler.to_quaternion()
    right, up = rotation @ Vector((1, 0, 0)), rotation @ Vector((0, 1, 0))
    points = [obj.matrix_world @ Vector(p) for obj in sc.objects
              if obj.type in ('MESH', 'FONT') and not obj.hide_render for p in obj.bound_box]
    xs, ys = [p.dot(right) for p in points], [p.dot(up) for p in points]
    cam.location += right * ((max(xs) + min(xs)) / 2 - cam.location.dot(right))
    cam.location += up * ((max(ys) + min(ys)) / 2 - cam.location.dot(up))
    data.ortho_scale = max(max(xs)-min(xs), (max(ys)-min(ys))*size[0]/size[1])*1.14
    sc.render.filepath = str(OUT / 'preview' / filename)
    bpy.ops.render.render(write_still=True)
    print('RENDERED', filename, flush=True)


if '--package-only' not in sys.argv:
    if '--layout-only' not in sys.argv:
        render('PRINTED_PARTS_OPEN', '01_printed_assembly.png', (580, -650, 520), (127, 162, 120))
        render('PRINTED_PARTS_CLOSED', '02_enclosure_inside.png', (520, -650, 650), (127, 162, 54), visible_ids={'P01'})
    render('INDIVIDUAL_PARTS_FULL_SIZE', '03_all_print_parts.png', (370, 340, 1600), (370, 340, 0), (1440, 1440))

reference = OUT / 'reference'
shutil.copy2(ROOT / 'FABRICATION.md', reference / 'FABRICATION_R3_LIFT.md')
table = '\n'.join('| ' + ' | '.join([
    r['id'], r['name_ko'], r['file'], str(r['quantity']),
    ' × '.join(f'{n:g}' for n in r['dimensions_mm']),
    f"{r['volume_mm3']/1000:.2f}",
]) + ' |' for r in rows)
removed_categories = {}
for r in report['non_printed_objects']:
    removed_categories[r['category']] = removed_categories.get(r['category'], 0) + 1
readme = f'''# R3-LIFT 위탁 출력 전달서

**견적 기준: 아래 4종을 각 1개, 총 1세트. 출력 대상은 `STL_print/`의 파일뿐입니다.**

R3-LIFT의 외형과 조립 좌표를 바탕으로 준비한 케이스 부품입니다. 회로·배선·스위치·모터·로드셀·베어링·축·나사는 출력 STL에서 제외했습니다. 원설계의 알루미늄 적재판·승강 프레임·금속 지지부·POM-C 램프·0.8 mm 판재 가드는 별도 제작/구매 대상입니다.

## 업체에 전달할 출력 조건

- **단위 mm, 배율 100%, 수량 각 1개.** STL에는 단위 정보가 없으므로 가져온 뒤 아래 크기와 대조해 주세요.
- **분할 없이 원래 크기로 출력합니다.** 가장 큰 케이스는 255 × 324 × 108 mm입니다. 프린터의 실제 작업 범위와 서포트·브림 여유를 포함해 출력 가능 여부를 알려 주세요.
- 원설계의 케이스 재료 후보는 PETG / ASA입니다. 업체가 가능한 공정·재료, 치수 정확도, 큰 평판의 휨 대책을 견적에 제안해 주세요. 특정 소재의 구조 성능을 검증한 상태는 아닙니다.
- 각 STL은 하나의 닫힌 고체이며 바닥 Z=0에 배치했습니다. 포함된 방향은 시작 방향이고, 업체가 출력 방향과 서포트를 조정할 수 있습니다. **크기 축소·부품 분할·구멍 확대·형상 변경은 협의 후 진행해 주세요.**
- 케이스의 정비구 위쪽, 패널 뒤쪽 고정 귀, 가로 구멍과 내부 지지대의 서포트 제거 접근성을 확인해 주세요. 내부 잔여 서포트가 남으면 조립을 방해합니다.
- 구멍은 원설계 공칭 형상입니다. 작은 예비 구멍의 후가공과 스위치 장착 홀은 실제 구매품을 기준으로 조립 시 맞춥니다. 모든 구멍을 정밀한 최종 끼워맞춤 치수로 보증한 도면은 아닙니다.
- 출력 후 지지재·버를 제거하고 바닥 평탄도, 덮개/정비 패널 맞춤, 보호판 나사 위치를 확인할 수 있도록 납품해 주세요.

## 출력 목록

| ID | 부품 | 파일 | 수량 | STL X × Y × Z (mm) | 모델 체적 (cm³) |
|---|---|---|---:|---|---:|
{table}

모델 체적은 형상 자체의 체적이며, 업체가 사용할 내부 채움·서포트·재료 소비량이나 견적 중량과 같지 않습니다. P03은 출력 방향으로 회전되어 있어 조립 좌표의 가로·세로·높이 순서와 다릅니다.

## 파일 열기

- `STL_print/`: **실제 출력 발주 대상 4개**.
- `PRINT_LIST.csv`: 엑셀에서 열 수 있는 치수·수량 목록.
- `r3_lift_printed_parts_only.blend`: 출력 부품만 들어 있습니다. `PRINTED_PARTS_OPEN` / `PRINTED_PARTS_CLOSED`는 조립 위치, `INDIVIDUAL_PARTS_FULL_SIZE`는 부품별 배치입니다. 배치 장면 전체를 한 번에 출력하지 않습니다.
- `preview/01_printed_assembly.png`: 출력 부품만 조립한 모습. 금속 적재판과 승강 기구는 표시하지 않습니다.
- `preview/02_enclosure_inside.png`: 일체형 케이스 내부와 지지대.
- `preview/03_all_print_parts.png`: 발주 대상 4개와 실치수.
- `NON_PRINTED_PARTS.csv`: 출력하지 않는 모델 부품과 제외 이유. 모델 객체 단위 목록이므로 나사 등 실제 구매 수량표를 대신하지 않습니다.
- `reference/r3_lift_mechanical_no_electronics.blend`: 회로·배선을 제거한 전체 기구 조립 참고본. **모터·금속·구매품이 보이므로 이 파일 전체를 출력하지 않습니다.** 기존 1~240프레임 개폐·승강 애니메이션을 유지합니다.
- `reference/FABRICATION_R3_LIFT.md`: 원설계의 금속·판재 가공과 조립 참고. 출력 부품의 분할 관련 원문보다 본 전달서의 위탁 출력 조건을 우선합니다.
- `print_manifest.json`: 사용한 원본 해시, 부품별 원본 대응, 파일 해시 및 기하 검사 결과.

## 출력 준비 과정에서 정리한 형상

1. 케이스 벽·바닥·덮개 지지부·보호판 기둥·스위치 지지부 25개를 기존 접촉 위치에서 하나의 고체로 합쳤습니다. 닫힘 외형 255 × 324 × 108 mm를 유지합니다.
2. 정비 패널과 안쪽 고정 귀 2개를 한 부품으로 합쳤습니다. 덮개와 보호판은 탈착 가능한 별도 출력물입니다.
3. 덮개 내부의 외부로 통하지 않는 작은 빈 공간 1개(약 24 mm³)를 채웠습니다. 외곽과 외부에 열린 구멍은 유지했습니다.
4. 가정용 베드에 맞춘 절단이나 축소는 하지 않았습니다. 27 mm 승강 구조의 설계 치수도 변경하지 않았습니다.

## 별도 가공·구매 대상

알루미늄 적재판 213.5 × 308 × 3 mm와 승강 프레임, 셀 고정/가동 스페이서, 금속 도어 가이드·잠금 부품, 축 고정/베어링/롤러 지지부, 슬라이더·모터 연결부는 원설계 재료로 별도 제작합니다. 경사 램프 4개는 POM-C 가공품, 움직이는 가드 4개는 0.8 mm PC/PET 판재입니다. 세부 원본 객체와 제외 이유는 CSV를 참조해 주세요.

**이번 패키지는 케이스 출력용 시제품 파일입니다.** STL의 닫힌 면·양의 부피·단일 고체·mm 크기·원점·원본 형상 대응은 소프트웨어로 검사했습니다. 실제 슬라이싱, 출력 공차·조립·하중·모터 구동 시험은 아직 하지 않았습니다. 4개 출력물만으로 승강 장치가 완성되는 것은 아니며 위 별도 부품이 필요합니다.
'''
(OUT / 'README.md').write_text(readme, encoding='utf-8')

html_rows = ''.join('<tr>' + ''.join(f'<td>{html.escape(str(value))}</td>' for value in (
    r['id'], r['name_ko'], r['file'], 1, ' × '.join(f'{d:g}' for d in r['dimensions_mm']))) + '</tr>' for r in rows)
page = f'''<!doctype html><html lang="ko"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>R3-LIFT 위탁 출력 전달서</title>
<style>body{{font:16px/1.7 "Malgun Gothic",sans-serif;color:#172d38;background:#edf2f4;margin:0}}main{{max-width:1040px;margin:32px auto;padding:44px;background:white}}h1{{margin:0;font-size:32px}}h2{{font-size:23px;margin-top:36px}}.tag{{color:#426572}}.lead{{background:#eaf3f4;border-left:5px solid #397c89;padding:20px}}table{{border-collapse:collapse;width:100%;font-size:14px}}td,th{{padding:12px;border-bottom:1px solid #d4e0e4;text-align:left}}img{{width:100%;height:auto}}.grid{{display:grid;grid-template-columns:1fr 1fr;gap:20px}}a{{color:#175d75}}.small{{font-size:14px;color:#425862}}@media(max-width:700px){{main{{padding:22px;margin:0}}.grid{{display:block}}table{{font-size:12px}}}}@media print{{body{{background:white}}main{{margin:0;padding:0}}h2{{break-after:avoid}}table,img{{break-inside:avoid}}}}</style>
<main><p class="tag">R3-LIFT / 3D PRINT SUPPLIER KIT</p><h1>위탁 출력 전달서</h1>
<p class="lead"><b>발주 기준: 케이스 부품 4종, 각 1개.</b><br>STL_print 폴더만 출력합니다. 단위 mm · 배율 100% · 분할 없음.<br>최대 부품 크기: <b>255 × 324 × 108 mm</b>.</p>
<div class="grid"><figure><img src="preview/01_printed_assembly.png"><figcaption>출력 부품만의 조립 상태</figcaption></figure><figure><img src="preview/02_enclosure_inside.png"><figcaption>벽과 지지대를 합친 일체형 케이스</figcaption></figure></div>
<h2>출력할 파일</h2><table><tr><th>ID</th><th>부품</th><th>STL</th><th>수량</th><th>X × Y × Z (mm)</th></tr>{html_rows}</table>
<p><a href="PRINT_LIST.csv">치수·수량 CSV</a> · <a href="README.md">상세 전달 조건</a> · <a href="NON_PRINTED_PARTS.csv">출력 제외 목록</a></p>
<h2>업체 확인 요청</h2><ul><li>원형 크기로 출력 가능한 장비와 공정, 재료, 치수 정확도, 납기를 제안해 주세요. 케이스의 원설계 재료 후보는 PETG / ASA입니다.</li><li>서포트와 브림 여유를 포함해 장비 작업 범위를 확인해 주세요. 큰 평판의 휨, 케이스 정비구 위쪽과 패널 고정 귀의 서포트 제거를 고려해 주세요.</li><li>단위는 mm입니다. 크기 축소·분할·구멍 확대·형상 변경은 협의 후 진행해 주세요. 업체의 출력 방향 조정은 가능합니다.</li><li>구멍은 원설계 공칭 형상입니다. 작은 예비 홀과 스위치 장착 홀은 실제 구매품 기준의 후가공이 필요할 수 있습니다.</li><li>지지재·버 제거 후 바닥 평탄도와 패널/덮개 맞춤을 확인할 수 있는 상태로 납품해 주세요.</li></ul>
<h2>4개 부품 전체</h2><img src="preview/03_all_print_parts.png" alt="출력 대상 4개와 실치수">
<h2>별도 제작·구매</h2><p>회로·배선·스위치·모터·센서·베어링·축·나사는 출력하지 않습니다. 알루미늄 적재판과 승강 프레임, 금속 지지부·잠금/도어 가이드, POM-C 램프와 0.8 mm 판재 가드는 원설계 재료로 별도 제작합니다.</p>
<p>케이스 벽과 지지부는 기존 접촉 위치에서 합쳤습니다. 정비 패널의 귀도 일체화했습니다. 덮개 안의 외부로 통하지 않는 약 24 mm³ 빈 공간만 채웠고 외형·개방 구멍은 유지했습니다.</p>
<p class="small">닫힌 면·양의 부피·단일 고체·원점·mm 치수·원본 대응 검사 완료. 실제 슬라이싱·출력 공차·조립·강도·구동 시험 전 시제품입니다. 출력물 4개 외에 별도 기구 부품이 필요합니다.</p></main></html>'''
(OUT / '업체전달서.html').write_text(page, encoding='utf-8')

# A deterministic file inventory accompanies the zip; no caches or Blender backups.
files = [p for p in OUT.rglob('*') if p.is_file() and p.name != 'DELIVERY_FILES_SHA256.json'
         and p.suffix not in ('.blend1', '.pyc')]
manifest = [{'file': p.relative_to(OUT).as_posix(), 'bytes': p.stat().st_size,
             'sha256': hashlib.sha256(p.read_bytes()).hexdigest()} for p in sorted(files)]
(OUT / 'DELIVERY_FILES_SHA256.json').write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
zip_path = ROOT / 'r3_lift_supplier_print.zip'
with zipfile.ZipFile(zip_path, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
    for path in sorted(OUT.rglob('*')):
        if path.is_file() and path.suffix not in ('.blend1', '.pyc'):
            archive.write(path, 'r3_lift_supplier_print/' + path.relative_to(OUT).as_posix())
with zipfile.ZipFile(zip_path) as archive:
    if archive.testzip() is not None:
        raise ValueError('ZIP integrity verification failed')
    stls = [p for p in archive.namelist() if p.endswith('.stl')]
    if len(stls) != 4 or not all('/STL_print/' in p for p in stls):
        raise ValueError('Unexpected printable contents in the supplier ZIP')
print('SUPPLIER_KIT_COMPLETE', zip_path, zip_path.stat().st_size, flush=True)
