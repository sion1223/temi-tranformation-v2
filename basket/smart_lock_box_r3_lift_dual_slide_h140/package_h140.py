"""Package the H140 flush-lift revision after its geometry checks pass."""
import csv
import hashlib
import html
import json
import shutil
import zipfile
from pathlib import Path
import manifold3d as md
import numpy as np
import trimesh

ROOT = Path(__file__).resolve().parent
OUT = ROOT / 'print_ready'
ZIP_NAME = 'r3_lift_dual_slide_H140_flush_STL'
manifest = json.loads((OUT / 'print_manifest.json').read_text(encoding='utf-8'))
validation = json.loads((ROOT / 'validation/geometry.json').read_text(encoding='utf-8'))
assert validation['pass'] and validation['tray_up_z_mm'] == 140 and validation['flush_top_gap_mm'] == 0
rows = manifest['parts']
quantity = sum(row['quantity'] for row in rows)
assert quantity == 133 and len(rows) == 10
for folder in ('reference', 'validation', 'source', 'FIT_TEST_ONLY'):
    (OUT / folder).mkdir(exist_ok=True)
shutil.copy2(ROOT / 'r3_lift_dual_internal_slide.blend', OUT / 'reference/r3_lift_dual_internal_slide.blend')
shutil.copy2(ROOT / 'validation/geometry.json', OUT / 'validation/geometry.json')
for name in ('kinematics.py', 'profile_drive.py', 'right_angle_drive.py', 'lift_flush.py',
             'build_dual_slide.py', 'export_metal_references.py', 'validate_dual_slide.py',
             'render_dual_slide.py', 'package_dual_slide.py', 'package_h140.py', 'verify_delivery.py'):
    shutil.copy2(ROOT / name, OUT / 'source' / name)
(OUT / 'source/REBUILD_NOTE.txt').write_text('Blender 4.5.3; numpy 1.26.4; trimesh 4.7.4; manifold3d 3.2.1; networkx 3.5; Pillow 11.3.\nWorkspace rebuild order: build_dual_slide.py, export_metal_references.py, validate_dual_slide.py, render_dual_slide.py, package_dual_slide.py, verify_delivery.py.\nScripts require the original sibling smart_lock_box_r3_lift/smart_lock_box_r3_lift.blend. The delivered STL and Blender models open independently.\nOriginal SHA256: '+manifest['source_sha256']+'\n', encoding='utf-8')

row = next(r for r in rows if r['id'] == 'P06')
mesh = trimesh.load_mesh(OUT / 'STL_print' / row['file'], process=True)
solid = md.Manifold(md.Mesh(np.asarray(mesh.vertices, np.float32), np.asarray(mesh.faces, np.uint32)))
axis = int(mesh.extents.argmax())
size, origin = mesh.extents+2, np.array([-1., -1., -1.])
size[axis], origin[axis] = 304/18*4, 0
cut = (solid ^ md.Manifold.cube(size).translate(origin)).to_mesh()
coupon = trimesh.Trimesh(np.asarray(cut.vert_properties)[:, :3], np.asarray(cut.tri_verts), process=True)
coupon.merge_vertices(digits_vertex=5)
coupon.update_faces(coupon.nondegenerate_faces())
coupon.remove_unreferenced_vertices()
coupon.apply_translation(-coupon.bounds[0])
assert coupon.is_watertight and coupon.is_winding_consistent and coupon.volume > 0 and len(coupon.split()) == 1
coupon.export(OUT / 'FIT_TEST_ONLY/T01_short_hinge_slat.stl')
(OUT / 'FIT_TEST_ONLY/READ_FIRST.txt').write_text('선행 맞춤 시험용. 본 발주 133개에는 포함되지 않습니다.\nT01 3개: 실제 P06을 약 67.556 mm로 줄인 힌지 시험편. Ø1.2 x 약 75 mm 핀 4개로 연결·굽힘 확인.\nP08 롤러 8개와 P09 휠 1개도 선행 출력해 핀/가이드/치형 맞춤을 확인하세요.\n통과 후 원길이 P06 304 mm 1개의 휨·핀 통과를 확인한 뒤 전체 수량을 출력하세요.\n', encoding='utf-8')

hardware = [
 ['H01', '덮개 감속모터', 2, 'Pololu #3046, 1000:1 HPCB 12 V / Ø3 D축', 'https://www.pololu.com/product/3046/specs', '기존 선택 모터. 가로 배치; 12 mm 단면이 수직.'],
 ['H02', '황동 직각 마이터 기어', 4, 'SDP/SI A 1B 4MY06020, m0.6 / 20T / 1:1 / Ø4 H8', 'https://shop.sdp-si.com/a-1b-4my06020.html', '허브 Ø7, 돌출 3, 전체 길이 6.4, 장착거리 10 mm. M2 고정나사 탭 추가 가공 필수. 공급·납기 확인.'],
 ['H03', '출력축 부싱', 2, 'igus GSM-0405-04, 내경4 / 외경5.5 / 길이4 mm', 'https://www.igus.com/ContentData/Products/Downloads/iglide_G300_FM_USen.pdf', '제조사 끼워맞춤 기준으로 출력 하우징 후가공.'],
 ['H04', '힌지 금속 핀', 42, '스테인리스 정밀 원봉 Ø1.2 × 320 mm', '', '덮개 한 조당 21개. 직선도·면취·버 제거.'],
 ['H05', '모터 고정 나사', 4, 'M1.6 × 3, 머리 외경≤3.2 / 높이≤1.1 mm', '', '전면 중심 간격9 mm. 실제 물림 약2.1 mm, 납품 모터 허용 깊이 대조.'],
 ['H06', '앞 가이드 나사', 11, 'M2 × 6, 낮은 머리', '', 'P04. Ø1.6 예비홀은 업체가 체결 방식에 맞게 탭 마감.'],
 ['H07', '뒤 가이드 접시 나사', 11, 'M2 × 5, 접시 머리 외경≤4.4 mm', '', 'P05 안쪽 면보다 돌출 금지. 적재판 뒤쪽 여유0.5 mm.'],
 ['H08', '휠 덮개 나사', 8, 'M2 × 5, 낮은 머리', '', 'P10 각4개.'],
 ['H09', '출력 기어 고정 무두나사', 4, 'M2 × 6', '', '각 출력 기어 허브에90도 간격2개 탭. P09 관통 여유홀을 지나 금속 허브에 체결.'],
 ['H10', '입력 기어 고정 무두나사', 2, 'M2 × 3', '', '각 입력 기어 허브1개 탭. 변환 슬리브의 방사 구멍을 지나 모터 D면을 누름.'],
 ['H11', '로드셀 고정단 긴 체결볼트', 2, 'M6, CAD 축방향 점유 길이54 mm', '', '39 mm 받침대 반영. 실제 머리/와셔/셀 탭 깊이로 주문 길이 결정; 바닥까지 조여 셀 손상 금지.'],
 ['R3', '기존 R3 하부 승강 기구', '1세트', 'PQ12-100-12-S, MGN7C, LM6UU, Ø6 축, 623ZZ, 프레임, 로드셀', '', '기존 장착 좌표·27 mm 승강 유지. 교체 가공품은 별도 표 참조.'],
 ['CTRL', '자동 구동 회로·위치 감지·제어', '별도', '덮개 모터2채널 + 리프트, 양쪽 열림/닫힘 감지, 걸림 정지', '', '회로·배선·센서 상세·펌웨어는 출력 패키지 범위 밖.'],
]
with (OUT / 'PURCHASED_HARDWARE.csv').open('w', newline='', encoding='utf-8-sig') as f:
    writer = csv.writer(f)
    writer.writerow(['ID', '품명', '수량', '규격', '제조사자료', '비고'])
    writer.writerows(hardware)

table = '\n'.join('| '+' | '.join([r['id'], r['name_ko'], str(r['quantity']), ' × '.join(f'{v:g}' for v in r['dimensions_mm']), f"[STL](STL_print/{r['file']})"])+' |' for r in rows)
readme = f'''# R3 LIFT H140 — 내부 수납 덮개와 상단까지 상승하는 적재판

**외형 255 × 324 × 140 mm. 이전 170 mm 설계에서 높이 30 mm 감소. 적재판 상면은 하강 113 mm → 상승 140 mm로, 상자 윗면과 일치합니다.**

플라스틱 출력 발주: **STL 10종 / 총 {quantity}개 / 상자 1세트**. 단위 mm, 배율 100%. 회로·모터·금속 기구는 출력 목록에서 제외합니다.

![실제 CAD 미리보기](preview/00_overview.png)

## 이번 변경

좌우 분절 덮개 두 조는 중앙에서 벌어져 양옆 벽 안으로 내려갑니다. 한 조의 슬랫을 22개에서 20개로 줄여 높이를 낮췄습니다. 바깥으로 돌출되지 않으며 완전 열림에서도 구동 곡선에 롤러 3개가 남습니다. 이 높이는 이번 검증 설계값이며 가능한 최소 높이라고 단정하지 않습니다.

기존 27 mm 리프트를 유지하고 로드셀·적재판 지지 구조를 32 mm 높였습니다. 전면 모터 두 개는 가로로 눕히고 구입 마이터 기어로 회전을 90° 전달합니다. 가이드와 테두리도 올라오는 적재판을 피하도록 수정했습니다.

| 항목 | 공칭 치수 |
|---|---|
| 상자 외형 | 255 × 324 × 140 mm |
| 적재판 | 213.5 × 297 × 3 mm, X24~237.5 / Y20~317 |
| 적재판 상면 | 하강 Z113 / 상승 Z140 mm |
| 승강량 / 지지 구조 상승분 | 27 mm / 32 mm |
| 닫힌 상태의 중앙 적재 높이 | 약18.1 mm: 적재판113 → 힌지 하단131.1 |
| 덮개 조별 구성 | 일반 슬랫19 + 선단 슬랫1, 힌지 피치6 mm |
| 덮개 가이드 이동량 | 110 mm |
| 적재판과 좌우 상단 테두리 | 한쪽0.5 mm 공칭 여유 |
| 적재판과 전면 하우징 / 뒤 가이드 | 각각0.5 mm 공칭 여유 |

A4 길이297 mm를 확보했지만 길이 방향 여유는 없습니다. 상승 시 상단까지 오는 대신 닫힌 적재 공간이 얕아집니다. 실제 처짐과 나사 머리 돌출은 적재 공간에서 추가로 차감됩니다.

## 출력 목록

| ID | 부품 | 수량 | STL X × Y × Z (mm) | 파일 |
|---|---|---:|---|---|
{table}

한 조는 P06 19개 + P07 1개 + P08 42개 + 금속 핀21개 + P09 1개입니다. P10은 고정 보호 덮개입니다. 좌우 동일 출력품을 반대로 조립합니다. 이전 H170의 긴 롤러·핀·가이드와 혼용하지 마세요.

STL은 개별 부품의 출력 시작 방향과 바닥 Z0으로 정리했습니다. 조립 장면 전체를 통째로 출력하지 않습니다. 최대324 mm 길이를 수용하는 업체 장비가 필요합니다. `printed_parts_only.blend`는 출력품만 있는 조립 참고 장면입니다.

## 먼저 확인할 출력 맞춤

가동 힌지는 PA12 SLS/MJF를 업체 검토용 공정 후보로 제시합니다. 업체 장비의 공차·휨에 맞춰 공정과 방향을 정하세요. 작은 구멍은 출력 후 청소와 리밍이 필요할 수 있습니다. 제조사도 구멍 길이와 조립 공차를 별도로 다룹니다. [Formlabs 설계 지침](https://formlabs.com/support/Design-specifications-for-3D-models-Fuse-1/)

| 부위 | CAD 공칭 |
|---|---|
| 핀 / 힌지 구멍 | Ø1.2 / Ø1.5 mm |
| 롤러 / 가이드 홈 | Ø3.4 / 폭4.2 mm, 롤러 길이2.5 mm |
| 핀 / 고정판 슬롯 | Ø1.2 / 폭2 mm |
| 힌지 축방향 교차 여유 | 0.6 mm |
| 슬랫 사이 굽힘 회피 반경 여유 | 0.25 mm |
| 중앙 맞댐 틈 | 0.6 mm |
| P09 / 황동 기어 허브 | Ø7.1 / Ø7 mm, 후가공 맞춤 |
| 가이드 판 / 케이스 결합면 | 0.15 mm 조립 회피, 실물 맞춤 마감 필요 |

`FIT_TEST_ONLY/`의 짧은 슬랫3개로 핀 삽입·30° 이상 굽힘을 먼저 확인합니다. 시험편은 본 발주133개에 포함되지 않습니다. 이어 원길이304 mm 슬랫1개, 롤러와 구동 휠을 시험해 전 길이 휨·마찰을 확인한 뒤 나머지 수량을 출력하세요. 공정의 자동 구멍 축소/보정이 가이드 치수에 영향을 주면 변경값을 기록합니다.

## 새로 필요한 가공품

**상단까지 올라오려면 아래 가공품을 함께 반영해야 합니다. 출력 케이스만 교체해서는 적재판이 140 mm까지 오르지 않습니다.** 참고 STL과 좌표는 `reference/metal_fabrication/`에 있으며 플라스틱 발주 수량과 분리했습니다.

| ID | 수량 | 제작 내용 |
|---|---:|---|
| M01 받침대 | 1 | 알루미늄6061, 36 × 25 × 39 mm. Ø6.4 관통홀2개, 중심(10.5,12)/(25.5,12), 최소XY 모서리 기준 |
| M02 적재판 | 1 | 알루미늄213.5 × 297 × 3 mm. CAD의 기존 로드셀 가동단 구멍 유지. 상면 나사 돌출 제거 |
| M03 과부하 스토퍼 | 4 | 강재 Ø4, 공칭 길이72.2 mm. 정상 하강 시 적재판 아래0.8 mm. 하단 체결·높이 조절은 기존 방식으로 마감 |
| M04 출력축 | 2 | 연마 강재 Ø4 × 18 mm, D면 깊이0.4 mm. 베어링 물림 구간은 제조사 맞춤 기준 |
| M05 변환 슬리브 | 2 | 황동 외경3.98 / 내경3.02 / 길이4.5 mm. 허브 쪽 끝에서1.5 mm에 Ø2.1 방사 구멍 |
| M06~M08 이동 가드 | 각1 | 기존0.8 mm PC/PET 판재 방식. 앞 가드 위치 이동, 좌우 가드 앞쪽 단축. 가공 참고 STL이며 일체 출력하지 않음 |
| 긴 M6 고정단 볼트 | 2 | CAD 점유 길이54 mm. 실제 머리·와셔·로드셀 탭 깊이에 맞춰 길이 확정 |

가공 참고 STL은 부품 외형과 예비홀을 전달합니다. 탭 공차, 스토퍼 하단 체결, 셀 제조사의 체결 깊이는 실물 기준으로 마감해야 합니다. 뒤쪽 이동 가드는 기존 형상을 재사용하고 전체 가드·적재판·로드셀 가동단을32 mm 높입니다. 높인 받침대는 하부 승강 프레임에 고정하며 계량 적재판을 고정 벽에 직접 연결하지 않습니다.

기존 하부 기구는 PQ12-100-12-S, MGN7C 레일, LM6UU4개와 Ø6 × 68 mm 수직축4개, 623ZZ4개와 POM 램프, 금속 승강 프레임을 재사용합니다. 하부 장착 좌표와 수평18 → 수직27 mm 운동은 유지했습니다. 원래 하부 가공 참고는 `reference/R3_LOWER_MECHANISM_REFERENCE.md`에 있습니다. 그 자료의 옛 케이스·덮개·7 mm 받침대·308 mm 적재판 치수는 이번 개정에 적용하지 않습니다.

## 모터와 직각 기어 조립

구매품은 [PURCHASED_HARDWARE.csv](PURCHASED_HARDWARE.csv)에 있습니다. 모터는 [Pololu #3046](https://www.pololu.com/product/3046/specs), 몸체 공간은 제조사 최대29.1 × 10 × 12 mm와9 mm D축을 반영했습니다. [모터 치수 도면](https://www.pololu.com/file/0J1487/pololu-micro-metal-gearmotors.pdf)

직각 기어는 [SDP/SI A 1B 4MY06020](https://shop.sdp-si.com/a-1b-4my06020.html)4개입니다. 모듈0.6, 20톱니, 축각90°, 1:1, 외경12.8, 허브Ø7, 전체 길이6.4, 장착거리10 mm 기준입니다. 구매 기어에는 고정 탭이 포함되지 않아 **황동 허브에 M2 방사 탭 추가 가공**이 필요합니다. [제조사 기어 도면](https://shop.sdp-si.com/media/pdf/80501152.pdf)

1. 양쪽 출력축 중심은 (X24 / X237.5, Z121.40889)입니다. 출력 기어 뒤 기준면은 Y2.75, 두 축의 교점은 Y12.75입니다. 입력 기어 뒤 기준면은 좌측 X34 / 우측 X227.5입니다. 장착거리10 mm를 기준으로 실제 치면 접촉과 백래시를 맞춥니다.
2. 모터 전면은 좌측 X36.25 / 우측 X225.25, 축 중심 Y12.75 / Z121.40889입니다. P04에 M1.6 나사2개씩 체결합니다. 머리는 파인 자리에 들어가야 하며 실제 물림 깊이를 모터 도면과 대조합니다.
3. 입력 기어 허브 뒤에서1.5 mm 위치에 M2 탭1개를 냅니다. M05의 방사 구멍과 모터 D면을 맞추고 M2 무두나사로 금속 축에 고정합니다. 얇은 변환 슬리브 자체에 탭을 내지 않습니다.
4. 출력 기어 허브 뒤에서1.5 mm 위치, 90° 간격으로 M2 탭2개를 냅니다. P09의 Ø2.2 여유홀과 일치시키고 M2 무두나사가 금속 허브에 물려 출력축을 고정하게 조립합니다. 한 나사는 D면에 닿습니다. 나사 끝단과 기어·롤러 경로의 간섭을 실물 확인합니다.
5. 출력축 뒤쪽에는 [igus GSM-0405-04](https://www.igus.com/ContentData/Products/Downloads/iglide_G300_FM_USen.pdf) 부싱을 Y15~19에 배치합니다. 출력 후 부싱 좌석을 제조사 끼워맞춤 규격으로 마감합니다. P10을 닫기 전 축방향 흔들림과 손 회전을 확인합니다.

Blender의 황동 기어는 **회전 외형만 모델링**했고 톱니는 구매품에 의존합니다. 두 기어의 치면 접촉과 동력 전달은 CAD 간섭 통과만으로 검증되지 않습니다. 선정품 공급·납기와 추가 탭 가공 가능 여부를 업체가 확인해야 합니다.

## 덮개와 리프트 조립 순서

1. 케이스와 분리형 가이드 홈을 청소하고 힌지 시험편을 확인합니다.
2. 기존 하부 승강 기구를 장착하고 새39 mm 받침대·긴 스토퍼·긴 셀 고정단 볼트를 반영합니다. 로드셀 위 적재판과 가드는 새 좌표로 조립합니다.
3. 조별 선단 P07 1개와 P06 19개를 Ø1.2 × 320 mm 핀21개로 연결합니다. 핀 위치 Y2.25~322.25, 앞 롤러 Y2.25~4.75, 뒤 롤러 Y319.75~322.25입니다.
4. 양쪽 포켓 안에 덮개를 넣고 앞뒤 롤러를 홈에 맞춥니다. P04/P05를 닫기 전에는 핀이 빠지지 않게 임시 지그를 사용합니다. 뒤 가이드의 접시 나사 머리는 Y317.5 면보다 돌출하지 않아야 합니다.
5. P09의 홈을 롤러 위상에 맞추고 직각 기어·모터를 조립합니다. P10 각4개 나사로 마감합니다. 전원을 넣기 전에 덮개 전 구간과 리프트를 손으로 확인합니다.
6. P03 보호판과 P02 정비 패널을 기존 M3 방식으로 마무리합니다. 양쪽 덮개가 완전히 내부 수납된 상태에서 적재판 상면 Z140, 하강 상태 Z113과 스토퍼 틈을 측정합니다.

## 자동 동작과 확인 범위

동작 순서는 **양쪽 덮개 완전 열림 확인 → 리프트 상승 → 리프트 완전 하강 확인 → 양쪽 덮개 닫힘**입니다. 두 덮개는 각자 끝 위치를 감지해야 합니다. 회로·배선·센서 장착 상세·제어 펌웨어는 포함하지 않았으며 전원만 연결해 자동 운전하는 완제품은 아닙니다.

STL10종의 닫힌 단일 고체·면 방향·양의 체적·치수·Z0·해시를 확인했습니다. 240프레임에서 힌지 간격·내부 수납·순서·적재판 높이를 확인했고 **{len(validation['solid_collision_frames_checked'])}개 위치**에서 선택한 새 부품과 주변 기구의0.01 mm³ 초과 고체 겹침이 없었습니다. 원본 해시는 유지했고 기존 리프트15개 변환값을 대조했습니다. [검증 기록](validation/geometry.json)

구입 기어 두 개의 맞물림 외형끼리는 검사에서 제외하며, 기존 연결 부품의 체결 접촉도 재검증하지 않았습니다. 실제 출력·전동 구동·하중·강성·마찰·내구·나사 돌출·공차 누적은 시험 전입니다. 기존 PQ12의 실측 유효 스트로크가18 mm보다 작으면 실제 상승량이 줄므로, 기구를 억지로 밀어 상단 높이를 맞추지 말고 조립 높이를 보정해야 합니다.

[동작 GIF](preview/05_internal_motion.gif) · [전체 동작 Blender](reference/r3_lift_dual_internal_slide.blend) · [출력품만 Blender](printed_parts_only.blend) · [금속·판재 가공 정보](reference/metal_fabrication/FABRICATION.json)
'''
(OUT / 'README_업체전달서.md').write_text(readme, encoding='utf-8')
old = (ROOT.parent / 'smart_lock_box_r3_lift/FABRICATION.md').read_text(encoding='utf-8')
(OUT / 'reference/R3_LOWER_MECHANISM_REFERENCE.md').write_text('# 이전 R3 하부 기구 참고 — 현재 H140 치수는 상위 전달서 우선\n\n이 파일은 이전 설계 기록입니다. 케이스·수동 덮개·잠금·적재판 길이·받침대 높이·스토퍼 높이·전장 설명은 현재 H140 개정에 적용하지 않습니다. 하부 레일·축·프레임·램프의 재사용 정보를 참고하세요.\n\n'+old, encoding='utf-8')

html_rows = ''.join('<tr>'+''.join('<td>'+html.escape(str(v))+'</td>' for v in [r['id'], r['name_ko'], r['quantity'], ' × '.join(f'{n:g}' for n in r['dimensions_mm'])])+f'<td><a href="STL_print/{r["file"]}">STL</a></td></tr>' for r in rows)
page = f'''<!doctype html><html lang="ko"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>R3 LIFT H140 · 상단까지 상승 · STL 전달서</title>
<style>body{{margin:0;background:#edf3f4;color:#173a46;font:16px/1.7 "Malgun Gothic",sans-serif}}main{{max-width:1140px;margin:auto;padding:32px 24px}}h1{{font-size:34px;line-height:1.4}}h2{{margin-top:32px}}a{{color:#126b84}}.card{{background:#fff;padding:24px;border-radius:14px;margin:20px 0}}img{{max-width:100%;border-radius:8px}}table{{width:100%;border-collapse:collapse}}td,th{{padding:10px;border-bottom:1px solid #d9e4e7;text-align:left}}.wide{{overflow:auto}}pre{{white-space:pre-wrap;font:14px/1.8 "Malgun Gothic",sans-serif}}.meta{{display:flex;gap:12px;flex-wrap:wrap}}.meta span{{padding:9px 15px;background:#d7e8ec;border-radius:6px}}.note{{border-left:4px solid #db9e54;padding-left:18px}}</style>
<main><p>업체 위탁 출력 · R3 LIFT H140</p><h1>높이는 낮추고,<br>적재판은 상자 윗면까지 올렸습니다.</h1><div class="meta"><span>255 × 324 × 140 mm</span><span>이전보다30 mm 낮음</span><span>적재판113 → 140 mm</span><span>STL10종 · {quantity}개</span></div>
<div class="card"><img src="preview/00_overview.png" alt="H140 닫힘·열림·리프트 상단 일치·절개 CAD"><p>두 덮개는 양옆 벽 안으로 수납됩니다. 모터를 전면에 가로로 배치하고 적재판 지지 구조를32 mm 높여 기존27 mm 리프트로 상단까지 올라옵니다.</p><p class="note">닫힌 적재 높이는 약18 mm입니다. 새 금속 받침대·스토퍼·직각 기어를 함께 반영해야 이 높이에 도달합니다.</p></div>
<h2>실제 CAD 동작</h2><div class="card"><img src="preview/05_internal_motion.gif" alt="덮개 내부 수납 후 적재판이 상단까지 올라오는 절개 동작"><p>전면을 잘라 내부를 보여주는 설명용 화면입니다. 구입 기어는 회전 외형 모델이며 실물 구동 시험 전입니다.</p></div>
<h2>출력 발주 목록</h2><p>단위 mm · 배율100% · 개별 STL 출력 · 금속·모터·회로 제외</p><div class="card wide"><table><thead><tr><th>ID</th><th>부품</th><th>수량</th><th>파일 크기 mm</th><th>파일</th></tr></thead><tbody>{html_rows}</tbody></table></div>
<p><a href="PRINT_LIST.csv">출력 수량 CSV</a> · <a href="PURCHASED_HARDWARE.csv">구매품 CSV</a> · <a href="README_업체전달서.md">상세 제작·조립 전달서</a> · <a href="reference/metal_fabrication/FABRICATION.json">변경 가공품 치수</a></p>
<div class="card"><strong>선행 맞춤 시험</strong><p>짧은 힌지3개로 핀과 굽힘을 확인하고, 원길이304 mm 슬랫1개로 휨을 확인한 뒤 전체 수량을 출력하세요. 시험편은 본 발주133개에 포함되지 않습니다.</p><a href="FIT_TEST_ONLY/T01_short_hinge_slat.stl">힌지 시험편 STL</a> · <a href="FIT_TEST_ONLY/READ_FIRST.txt">시험 안내</a></div>
<div class="card"><strong>검사 상태</strong><p>STL10종, 240프레임 운동과 {len(validation['solid_collision_frames_checked'])}개 위치의 공칭 기하 검사 통과. 적재판 상면은 상승 시140 mm로 확인했습니다. 실제 기어 맞물림·출력 공차·하중·자동 전동 운전은 시험 전입니다. 회로·위치 감지·제어 펌웨어는 별도입니다.</p><a href="validation/geometry.json">검사 데이터</a> · <a href="reference/r3_lift_dual_internal_slide.blend">전체 동작 Blender</a> · <a href="printed_parts_only.blend">출력품만 Blender</a></div>
<details><summary>전체 제작·조립 전달서 펼치기</summary><pre>{html.escape(readme)}</pre></details></main></html>'''
(OUT / '업체전달서.html').write_text(page, encoding='utf-8')
(ROOT / 'README.md').write_text('# R3 LIFT H140 — 낮은 상자와 상단 일치 리프트\n\n외형255 × 324 × 140 mm, 기존170 mm보다30 mm 낮췄습니다. 적재판 상면113 → 140 mm, 닫힌 적재 높이 약18 mm.\n\n[업체 전달용 STL ZIP]('+ZIP_NAME+'.zip) · [미리보기·전달서](print_ready/업체전달서.html) · [상세 조립](print_ready/README_업체전달서.md)\n\n출력10종133개. 새 금속 받침대와 직각 기어 등 구매·가공품 필요. 회로와 실물 시험은 별도입니다. 이전 H170 및 원본 R3 파일은 보존했습니다.\n', encoding='utf-8')

inventory = [{'file': p.relative_to(OUT).as_posix(), 'sha256': hashlib.sha256(p.read_bytes()).hexdigest(), 'bytes': p.stat().st_size}
             for p in sorted(OUT.rglob('*')) if p.is_file() and p.name != 'DELIVERY_FILES_SHA256.json']
(OUT / 'DELIVERY_FILES_SHA256.json').write_text(json.dumps(inventory, ensure_ascii=False, indent=2)+'\n', encoding='utf-8')
with zipfile.ZipFile(ROOT / (ZIP_NAME+'.zip'), 'w', compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
    for path in sorted(OUT.rglob('*')):
        if path.is_file():
            archive.write(path, ZIP_NAME+'/'+path.relative_to(OUT).as_posix())
print('PACKAGED', ZIP_NAME, len(inventory)+1, 'files', flush=True)
