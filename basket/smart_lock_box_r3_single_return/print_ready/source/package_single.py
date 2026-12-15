"""Build the supplier STL archive only after complete geometry validation."""
import csv,hashlib,html,json,shutil,zipfile
from pathlib import Path
import manifold3d as md,numpy as np,trimesh
ROOT=Path(__file__).resolve().parent
OUT=ROOT/'print_ready'
ZIP_NAME='r3_single_left_floor_return_H129_STL'
m=json.loads((OUT/'print_manifest.json').read_text(encoding='utf-8'))
v=json.loads((ROOT/'validation/geometry.json').read_text(encoding='utf-8'))
e=json.loads((ROOT/'validation/engineering.json').read_text(encoding='utf-8'))
assert v['pass'] and len(v['solid_collision_frames_checked'])==240
assert m['shutter_count']==1 and m['weighing_retained'] and m['outside_mm']==[255,324,129]
rows=m['parts'];quantity=sum(r['quantity'] for r in rows)
assert len(rows)==14 and quantity==138
for folder in ('reference','validation','source','FIT_TEST_ONLY'):(OUT/folder).mkdir(exist_ok=True)
shutil.copy2(ROOT/'r3_single_left_floor_return.blend',OUT/'reference/r3_single_left_floor_return.blend')
for filename in ('geometry.json','engineering.json'):shutil.copy2(ROOT/'validation'/filename,OUT/'validation'/filename)
for filename in ('build_single.py','kinematics.py','profile_drive.py','right_angle_drive.py','direct_lift.py',
                 'validate_single.py','engineering_report.py','render_single.py','package_single.py','verify_delivery.py'):
    shutil.copy2(ROOT/filename,OUT/'source'/filename)
(OUT/'source/REBUILD_NOTE.txt').write_text('The delivered STL and Blender scenes open independently.\nTo regenerate within the original workspace: Blender 4.5.3, numpy1.26.4, trimesh4.7.4, manifold3d3.2.1, networkx3.5, Pillow11.3.\nOrder: build_single.py -> validate_single.py -> engineering_report.py -> render_single.py -> package_single.py -> verify_delivery.py.\nThe build and validation scripts use sibling smart_lock_box_r3_lift/smart_lock_box_r3_lift.blend to preserve its original tray and load-cell geometry. Only those two parts are inherited.\nOriginal SHA256: '+m['source_sha256']+'\n',encoding='utf-8')

# Short coupon made from the exact delivered slat.
r=next(r for r in rows if r['id']=='P06')
mesh=trimesh.load_mesh(OUT/'STL_print'/r['file'],process=True)
solid=md.Manifold(md.Mesh(np.asarray(mesh.vertices,np.float32),np.asarray(mesh.faces,np.uint32)))
axis=int(mesh.extents.argmax());size=mesh.extents+2;origin=np.array([-1.,-1.,-1.])
size[axis]=304/18*4;origin[axis]=0
cut=(solid^md.Manifold.cube(size).translate(origin)).to_mesh()
coupon=trimesh.Trimesh(np.asarray(cut.vert_properties)[:,:3],np.asarray(cut.tri_verts),process=True)
coupon.merge_vertices(digits_vertex=5);coupon.update_faces(coupon.nondegenerate_faces());coupon.remove_unreferenced_vertices()
coupon.apply_translation(-coupon.bounds[0])
assert coupon.is_watertight and len(coupon.split())==1 and coupon.volume>0
coupon.export(OUT/'FIT_TEST_ONLY/T01_short_hinge_slat.stl')
(OUT/'FIT_TEST_ONLY/READ_FIRST.txt').write_text('선행 맞춤 시험용이며 본 발주138개에 포함되지 않습니다.\nT01 3개와 직선 핀 Ø1.2 x 약75mm 4개를 사용해 핀 삽입·굽힘을 확인합니다.\n이어 원길이304mm P06 1개, P08 롤러8개, P09 휠1개로 휨·핀/가이드/치형 맞춤을 확인합니다.\n곡선 가이드는 위·아래 두 번 굽히므로 양쪽 굽힘 구간과 바닥 이행부를 모두 확인한 뒤 본 수량을 출력합니다.\n',encoding='utf-8')

motor_url=e['sources']['motor']
bearing_url=e['sources']['bearing']
hardware=[
 ['H01','덮개 감속모터',2,'Pololu #3046, 1000:1 HPCB 12V, Ø3 D축','https://www.pololu.com/product/3046/specs','왼쪽 위·아래. 상하 출력축의 위상 동기 제어 필요.'],
 ['H02','황동 직각 마이터 기어',4,'SDP/SI A 1B 4MY06020, m0.6, 20T, Ø4 H8','https://shop.sdp-si.com/a-1b-4my06020.html','장착거리10, 길이6.4, 허브Ø7. 출력허브2탭/입력허브1탭 M2 추가 가공.'],
 ['H03','출력축 부싱',2,'igus GSM-0405-04, 4x5.5x4mm','https://www.igus.com/ContentData/Products/Downloads/iglide_G300_FM_USen.pdf','제조사 끼워맞춤에 맞춰 출력 좌석 마감.'],
 ['H04','덮개 힌지 핀',40,'스테인리스 정밀 원봉 Ø1.2 x320mm','','핀40개, 롤러80개. 버 제거·직선도 확인.'],
 ['H05','덮개 출력축 가공',2,'강재 Ø4 x18mm, D면 깊이0.4mm','','right_angle_drive.py/전체 Blender 기준.'],
 ['H06','입력축 변환 슬리브 가공',2,'황동 외경3.98/내경3.02 x4.5mm','','허브 뒤1.5mm 위치 Ø2.1 방사구멍. 슬리브 자체에 탭 금지.'],
 ['H07','직접 승강 모터·나사·너트',2,'8E11S0504SC5-100RS, 20x20x28.2mm, 0.5A/상, Tr3.5x1',motor_url,'모터 전면부터 나사 길이75.3mm로 제조사 주문가공. 기본100mm 제품은 뚜껑에 간섭.'],
 ['H08','긴 직선 베어링',4,'THK LM6LUU, 내경6/외경12/길이35mm',bearing_url,'F01 관통 분할 클램프에 삽입. 씰/실물 폭과 제조사 하우징 끼워맞춤 확인.'],
 ['H09','수직 가이드 축',4,'연마·열처리 강재 Ø6 x102mm','','F06 가공 참고와 같은 부품. 별도 중복 발주하지 않음.'],
 ['H10','무게 센서',1,'기존 Zemic L6D 3kg 규격','','기존 모델 유지. 물품1.2kg 외에 계량판/가동단 무게 포함.'],
 ['H11','승강 모터 전면 나사',8,'M2x5, 머리 Ø3.8 x높이1.5mm 이하','','전면15.4mm 사각 피치, 물림2mm. 모터 탭 깊이2.4mm 최대.'],
 ['H12','승강 너트 고정 나사',6,'M3x6, 머리 Ø5.5 x높이3mm 이하','','F01 너트 받침3mm의 Ø2.5 예비홀을 M3 탭 가공. PCD12.7, 120도3개.'],
 ['H13','승강 모터 바닥 나사',4,'M3x6','','P11 발과 케이스. 출력 예비홀을 업체 체결 방식으로 마감.'],
 ['H14','가이드 하부 소켓 나사',8,'M2, 유효 길이9mm, 머리 Ø3.8 x높이1.4mm 이하','','M2x10을 업체에서9mm로 마감. P12 카운터보어 안으로 머리 수납.'],
 ['H15','앞 가이드 상부 나사',4,'M2x16, 머리 Ø3.8 x높이1.4mm 이하','','P13 카운터보어 수납, 적재판 통과면에 돌출 금지.'],
 ['H16','뒤 가이드 상부 나사',4,'M2, 유효 길이24mm, 낮은 머리','','필요 시 M2x25를24mm로 마감. P14 카운터보어 수납.'],
 ['H17','가이드 축 무두나사',6,'M2x3, 평끝','','하부4 + 앞 상부2. 앞뒤 레일을 닫기 전에 접근·체결.'],
 ['H18','뒤 상부 축 무두나사',2,'M2x8, 평끝','','뒤 레일을 닫기 전 체결.'],
 ['H19','베어링 클램프 체결',4,'M2.5x18 볼트 + M2.5 너트 각4개','','분할 폭0.8mm. 베어링 껍질이 변형되지 않게 제조사 조립 기준 적용.'],
 ['H20','앞 복귀 레일 나사',11,'M2x6, 머리 Ø3.6 x높이1.4mm 이하','','P04. 새 좌표만 사용. 바닥 통로를 관통하지 않음.'],
 ['H21','뒤 복귀 레일 나사',11,'M2x5 접시머리, 머리 Ø4.4mm 이하','','P05 안쪽 Y317.5 면과 평면 유지.'],
 ['H22','바닥 수납 통로 패널 나사',6,'M2x6 접시머리, 머리 Ø4.4mm 이하','','P03 아래에서 체결. 접시머리는 바닥면에 수납.'],
 ['H23','덮개 구동 휠 보호판 나사',8,'M2x5, 낮은 머리','','P10, 새 볼트 원 반경14mm. 이전 판과 혼용 금지.'],
 ['H24','덮개 모터 전면 나사',4,'M1.6x3, 머리 Ø3.2/높이1.1mm 이하','','앞쪽 모터2개, 각2개. 실제 물림·허용 깊이 대조.'],
 ['H25','출력 기어 무두나사',4,'M2x6','','각 출력 황동허브의 M2 방사 탭2개와 P09 여유홀 정렬.'],
 ['H26','입력 기어 무두나사',2,'M2x3','','황동허브 탭에서 변환 슬리브 구멍을 지나 모터 D면에 체결.'],
 ['H27','로드셀 고정단 볼트',2,'M6, CAD 축방향 점유15mm','','머리/와셔/센서 탭 깊이에 맞춰 업체가 길이 확정. 참고 외형은 나사산 생략.'],
 ['H28','로드셀 가동단 평면 볼트',2,'M6, 가공 머리 Ø10.6 x높이1.4mm 이하','','상면 돌출 없는 맞춤 가공품. 일반 소켓머리 볼트로 대체 금지.'],
 ['H29','과부하 스토퍼 체결',4,'M3x6, 머리 Ø5.5 x높이3mm 이하','','F04 하단에 M3 깊이8mm 막힌 탭 추가 가공. F01 아래에서 체결, 기준 여유0.8mm 조정.'],
 ['H30','정비 패널 나사',2,'M3x6, 낮은 머리','','P02 앞에서 체결.'],
 ['LOCK','잠금장치·걸쇠','별도','오른쪽 설치, M3 예비홀4개: Y34 x Z10mm 피치','','장치 모델 미정. 실제 걸쇠/잠금력/센서 설계는 포함하지 않음.'],
 ['CONTROL','구동·계량 회로와 위치 감지','별도','덮개2채널, 승강 스텝드라이버2채널, 상하한·닫힘·잠금 감지','','회로·배선·펌웨어는 출력품에 포함하지 않음. 단계별 작동 검증 필요.'],
]
with (OUT/'PURCHASED_HARDWARE.csv').open('w',newline='',encoding='utf-8-sig') as f:
    writer=csv.writer(f);writer.writerow(['ID','품명','수량','규격','제조사자료','조립·가공 메모']);writer.writerows(hardware)
fab=m['lift']['fabrication']
with (OUT/'FABRICATION_LIST.csv').open('w',newline='',encoding='utf-8-sig') as f:
    writer=csv.writer(f);writer.writerow(['부품','수량','재료','X_mm','Y_mm','Z_mm','참고_STL','주의'])
    for r in fab:writer.writerow([r['object'],r['quantity'],r['material'],*r['dimensions_mm'],'reference/fabrication/'+r['file'],'금속/판재 가공 참고. 플라스틱 출력 제외. 탭·끼워맞춤은 전달서 기준으로 후가공.'])
part_table='\n'.join('| '+' | '.join([r['id'],r['name_ko'],str(r['quantity']),' × '.join(f'{n:g}' for n in r['dimensions_mm']),f"[STL](STL_print/{r['file']})"])+' |' for r in rows)
clear_volume=213.5*277.5*45.1/1e6
readme=f'''# R3 한쪽 개폐·바닥 수납 — H129 업체 전달서

외형 **255 × 324 × 129 mm**, 물품 **1.2kg 설계 기준**, 기존 무게 측정 기능 유지. 한 장의 분절 덮개가 **왼쪽 위 → 왼쪽 벽 → 왼쪽 아래 → 바닥 전용 통로**로 이동합니다. 기존 핀으로 연결한 분절 슬라이드 원리를 유지했습니다.

본 발주: **STL 14종 / 총138개 / 상자1세트**. 단위 mm, 배율100%. 모터·회로·센서·금속 프레임·적재판은 플라스틱 출력 목록에 넣지 않습니다. `reference/fabrication/`은 별도 가공 참고입니다.

![실제 CAD](preview/00_overview.png)

## 유지한 기능과 변경한 구조

무게 센서와 계량판을 유지하고, 삼각형 램프·수평 슬라이더·중간 보호 데크를 제거했습니다. 바닥의 소형 나사축 모터2개가 적재판을 직접 올립니다. 앞·뒤에 승강 구동점을 나누고 네 개의 수직 가이드로 지지합니다. 장비용 바닥과 가동 적재판 사이에 별도의 고정 수평 데크는 없습니다. 그 아래에는 덮개 복귀용9mm 통로와 탈착 바닥판 P03이 있습니다. **P03은 기존 S_GUARD_DECK가 아닙니다.**

오른쪽 덮개 구동부와 오른쪽 수납 레일을 없애고, 덮개 구동부2개를 왼쪽 상단·하단으로 모았습니다. 오른쪽에는 잠금장치 고정용 보강면과 M3 예비홀4개를 만들었습니다. 잠금장치 모델은 정하지 않았으므로 **실제 잠금장치·걸쇠는 포함하지 않았습니다**. 기성 장치 선정 후 선단 슬랫의 걸쇠 위치와 체결 상세를 확정하세요.

| 항목 | 치수·조건 |
|---|---|
| 전체 외형 | 255 × 324 × 129mm. 이전 H140보다11mm 낮음 |
| 내부 CAD Z 기준 | 장비 바닥 밑면 Z0, 덮개 통로 바닥 Z−9, 상자 윗면 Z120 |
| 실제 바닥부터 적재판 상면 | 하강75 → 상승129mm |
| 직접 승강량 | 54mm |
| 적재판 외곽 | 213.5 × 297 × 3mm, X24~237.5 / Y20~317 |
| 완전히 막힘 없는 적재 사각형 | 213.5 × 277.5mm, 뒤 가이드 모서리 회피부 제외 |
| 닫힌 상태 공칭 적재 높이 | 45.1mm, 힌지 최하단 기준. 실물 휨/공차 추가 차감 |
| 사각형 기준 공칭 적재 용적 | 약{clear_volume:.2f}L |
| 덮개 | 일반 슬랫38 + 선단1, 핀40, 롤러80 |
| 덮개 가이드 이동량 | 222mm, 완전 열림 때 상단 개구부 확보 |
| 구동 휠 | 왼쪽 위·아래 각1개, 피치6mm / 12톱니 |
| 승강 모터 몸체 | 20 × 20 × 28.2mm, 2개 |
| 나사축 / 가이드 축 | 모터 전면부터75.3mm / Ø6 ×102mm 4개 |
| 1층 회로 예약 공간 | 95 ×185 ×20mm, CAD X85~180/Y85~270/Z6~26 |

**129mm는 이번 설계값이며 가능한 절대 최소 높이를 입증한 값은 아닙니다.** 무게 센서와54mm 승강량, 아래 복귀 곡률을 함께 수용했습니다. 이전 H140의 적재 높이 약18.1mm보다 늘어났습니다. 뒤쪽 두 코너의 가이드 회피부와 후방 나사축 구멍은 적재판 STL에 반영했습니다.

## 플라스틱 출력 목록

| ID | 부품 | 수량 | 출력 방향 X × Y × Z mm | 파일 |
|---|---|---:|---|---|
{part_table}

STL은 각각 바닥 Z0으로 정리했습니다. 최대324mm 길이를 수용하는 업체 장비가 필요합니다. 조립 장면 전체를 통째로 출력하지 마세요. P04/P05는 좌우 두 통로가 있던 이전 파일과 다릅니다. P10은 지름31.4mm, 나사 원 반경14mm로 변경했으므로 이전 보호판과 혼용하지 마세요.

작은 힌지 구멍, 긴 슬랫과 얇은 바닥판의 휨을 업체 공정으로 확인해야 합니다. 힌지 핀 Ø1.2/구멍Ø1.5, 롤러Ø3.4/홈 폭4.2, 판의 핀 슬롯 폭2.0, 힌지 축방향 여유0.6, 굽힘 회피 반경 여유0.25mm입니다. 가이드와 본체 결합면에는0.15mm 공칭 조립 여유가 있습니다. 숫자는 프린터 보정 전 CAD 치수입니다.

먼저 `FIT_TEST_ONLY/`의 짧은 슬랫3개와 롤러·휠을 출력해 맞춤을 확인하고, 원길이304mm 슬랫1개로 핀 통과·휨을 확인한 다음 본 수량을 출력하세요. 시험편은138개에 포함되지 않습니다.

## 별도 금속·판재 가공

[FABRICATION_LIST.csv](FABRICATION_LIST.csv)와 [가공 참고 형상·좌표](reference/fabrication/FABRICATION.json)를 함께 전달하세요. 참고 STL은 나사산/공차가 확정된 가공 도면을 대신하지 않습니다.

- F01: 알루미늄 개방형 승강 프레임. 전체 판 형태가 아닌 가로대와 리브입니다. 긴 베어링을 관통 구멍에 끼운 뒤 분할 클램프로 고정하므로 조립이 가능합니다. 너트 플랜지는3mm 받침 **위**에 놓고, Ø2.5 예비홀3개씩을 M3 탭 가공합니다.
- F02/F03: 무게 센서 고정단/가동단의3mm 스페이서. 계량판을 케이스나 고정 가이드에 직접 연결하지 않습니다.
- C_CARGO_TRAY: 알루미늄 계량판. 가동단 볼트 머리와 판 상면을 일치시킵니다. CAD 머리 허용은Ø10.6 ×높이1.4mm이며 맞춤 가공품입니다.
- F04: Ø4 ×27.2mm 과부하 스토퍼4개. 참고 외형에 추가하여 하단 M3 막힌 탭을 깊이8mm 가공하고, 프레임 아래에서 M3x6으로 체결합니다. 정상 무부하 때 판 아래0.8mm 틈을 맞춘 뒤 실제 센서 처짐에 맞춰 조정합니다.
- F05: 0.8mm PC/PET 이동 측면 가드. 비내력 판재이며 계량판 측면에 접착 고정합니다. 고정 벽에 닿거나 무게 센서를 우회하는 접촉을 만들지 않습니다.
- F06: Ø6 ×102mm 연마 가이드 축4개. 구매품 H09와 동일합니다.
- 덮개 출력축2개와 황동 변환 슬리브2개는 H05/H06 및 `right_angle_drive.py`/전체 조립 Blender에 있는 형상으로 가공합니다. 구매 황동 기어에는 M2 방사 탭을 추가해야 합니다.

센서의 실제 탭 깊이, 모터 나사 물림, 베어링 끼워맞춤은 입고품 도면과 대조해 마감합니다. 짧게 지정된 M2 나사와 계량판 평면 머리 볼트는 표준품 치수라고 가정하지 마세요.

## 모터·축·구동 조건

덮개 모터는 [Pololu #3046](https://www.pololu.com/product/3046/specs), 직각 전달은 [SDP/SI A 1B 4MY06020](https://shop.sdp-si.com/a-1b-4my06020.html) 기어4개입니다. 두 출력축은 CAD (X24, Z{120-7-6/(2*np.sin(np.pi/12)):.5f})와 (X24, Z{ -3+6/(2*np.sin(np.pi/12)):.5f})에 있습니다. 전면 기준 Y12.75에서 두 직각 축이 만납니다. 구입 마이터 기어는 회전 외형만 모델링했으며 실제 치면은 구매품에 의존합니다. [모터 도면](https://www.pololu.com/file/0J1487/pololu-micro-metal-gearmotors.pdf), [기어 도면](https://shop.sdp-si.com/media/pdf/80501152.pdf).

처음 닫힌 상태에서는 덮개 꼬리가 아래 휠까지 닿지 않습니다. 아래 휠은 진입 전에는 힘을 전달하지 않고, 꼬리가 도착할 때 위상이 맞아야 합니다. 진입 후 위·아래 휠을 같은 덮개 이송량에 맞춰 제어해야 합니다. 단순히 두 DC 모터에 같은 전압만 걸어 동기화된다고 가정하지 마세요. 실제 위치/회전 검출과 전류 제한을 포함한 제어는 별도입니다. CAD의 `kinematics.py`와 애니메이션은 조립 위상 참고입니다.

승강은 [StepperOnline 8E11S0504SC5-100RS]({motor_url}) 2개입니다. 0.5A/상, 나사 리드1mm입니다. 기본100mm 축은 이 상자에 들어가지 않으므로 **모터 전면부터75.3mm로 제조사 주문가공**해야 합니다. 모터 조립체에 붙은 상태로 임의 절단하지 않습니다. [제조사 치수도](https://www.stepperonline.ca/image/catalog/dimensions/8E11S0504SC5-100RS_Dimension.svg).

초기 승강 시험은 **1mm/s, 54mm 상승 약54초**, 제조사 곡선의24V 정전류 드라이버/0.5A 조건을 기준으로 잡았습니다. 미리보기 재생시간은 실제 속도가 아닙니다. 이동 기구 질량은 허용분을 포함해 약{e['estimated_moving_dead_mass_kg']:.2f}kg로 추정했습니다. 물품1.2kg을 더한 가장자리 적재 조건에서 필요한 축당 힘은 약{e['worst_required_N_per_motor']:.1f}N, 곡선 약39N에0.65를 적용한 검토값은25.35N입니다. 이 계산은 공차·마찰·센서 질량을 확정한 실측 성능이 아닙니다. [제조사 추력 곡선]({e['sources']['curve']}), [계산·가정 전체](validation/engineering.json).

두 승강 축은 독립 원점 복귀와 동기 상승/하강이 필요합니다. 탈조나 좌우 높이 차이가 발생하면 정지하도록 하고, 전원 상실 시 하중 유지도 실물 확인 대상입니다. 속도를 높이려면 중앙/가장자리1.2kg 적재로 재시험하세요. [THK LM6L 치수·하중 자료]({bearing_url})의6×12×35mm 베어링을 기준으로 했습니다.

## 조립 순서

1. 출력품을 세척하고 가이드·힌지 시험편의 맞춤을 확인합니다. P03 바닥 통로 패널과 앞뒤 레일은 열어 둡니다.
2. P11 모터 고정대2개, P12 가이드 하부 소켓4개, 모터2개를 장착합니다. 모터 축 위치는 앞(X100,Y16), 뒤(X161,Y306)입니다. 아래쪽 덮개 모터 자리에는 케이스 바닥에 별도 회피 포켓이 있습니다.
3. F01에 긴 베어링4개와 승강 너트2개를 조립합니다. 모터 축·가이드에 끼우고 상부 P13/P14를 체결합니다. 축 무두나사는 레일로 가려지기 전에 조입니다.
4. F02, 기존 무게 센서, F03, 계량판과 측면 가드를 조립합니다. 셀 고정단/가동단의 하중 경로가 다른 프레임 접촉으로 우회하지 않는지 확인합니다.
5. P07 한 개와 P06 38개를 금속 핀40개로 이어 덮개 한 장을 만듭니다. 핀 양 끝에 롤러80개를 끼워 앞뒤 홈에 넣습니다. 위·아래 곡선을 따라 바닥까지 손으로 이동시켜 봅니다.
6. 두 덮개 구동 휠·직각 기어·부싱·모터를 위상에 맞춰 장착합니다. P04/P05와 P10을 체결하고 P03 바닥 패널, P02 정비 패널을 닫습니다. 뒤쪽 접시머리는 적재판 통과면에 돌출하지 않아야 합니다.
7. 오른쪽 잠금장치와 선단 걸쇠를 실제 구매품에 맞춰 설치합니다. 잠금 해제 확인 → 덮개 완전 열림 → 적재판 상승 → 적재판 완전 하강 → 덮개 닫힘 → 잠금 확인 순서를 적용합니다.

## 확인한 범위

STL14종은 모두 닫힌 단일 고체, 일관된 면 방향, 양의 체적, 치수와 Z0, SHA256을 확인했습니다. **240개 정수 프레임 전체**에서 덮개 경로·힌지 피치·완전 열림·계량판 상단 일치와0.01mm³ 초과 예상 밖 고체 겹침을 검사했습니다. 상단 휠에는 최소{v['minimum_drive_rollers_engaged']}개 롤러가 남고 완전 열림에서 아래 휠에도3개가 남습니다. 바닥 수납판과 덮개 사이 최소 공칭 수직 틈은 약{v['shutter_to_duct_bottom_gap_mm']:.2f}mm입니다.

추가된 레일/바닥 나사와 직동부 나사 머리는 검사에 포함했습니다. 나사산-예비홀 접촉 및 구매 마이터 기어/축 맞물림 외형은 기록된 쌍만 제외합니다. F04 추가 탭 체결, 센서 고정 볼트의 최종 머리/와셔, 실제 잠금장치, 배선과 제어는 실물 제작 검토에 포함하세요. 연속 프레임 사이 운동, 출력 공차, 처짐·강도, 마찰·마모, 센서 정확도, 전동 동작과1.2kg 하중은 **실물 시험 전**입니다. CAD 검사 통과가 정격 하중 인증을 뜻하지 않습니다.

[동작 GIF](preview/05_internal_motion.gif) · [전체 조립 Blender](reference/r3_single_left_floor_return.blend) · [출력품만 Blender](printed_parts_only.blend) · [검사 데이터](validation/geometry.json) · [구매품 CSV](PURCHASED_HARDWARE.csv)
'''
(OUT/'README_업체전달서.md').write_text(readme,encoding='utf-8')
html_rows=''.join('<tr>'+''.join('<td>'+html.escape(str(a))+'</td>' for a in (r['id'],r['name_ko'],r['quantity'],' × '.join(f'{x:g}' for x in r['dimensions_mm'])))+f'<td><a href="STL_print/{r["file"]}">STL</a></td></tr>' for r in rows)
page=f'''<!doctype html><html lang="ko"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>R3 한쪽 개폐 · 바닥 수납 H129</title>
<style>body{{margin:0;background:#edf3f4;color:#173a46;font:16px/1.75 "Malgun Gothic",sans-serif}}main{{max-width:1100px;margin:auto;padding:28px 24px}}h1{{font-size:34px;line-height:1.35}}h2{{margin-top:32px}}a{{color:#17687d}}.card{{background:white;padding:24px;border-radius:12px;margin:20px 0}}img{{max-width:100%;border-radius:8px}}table{{border-collapse:collapse;width:100%}}td,th{{padding:9px;text-align:left;border-bottom:1px solid #d9e4e7}}.wide{{overflow:auto}}.meta{{display:flex;gap:10px;flex-wrap:wrap}}.meta span{{background:#d7e8ec;border-radius:6px;padding:8px 12px}}pre{{white-space:pre-wrap;font:14px/1.8 "Malgun Gothic",sans-serif}}.note{{border-left:4px solid #d59950;padding-left:16px}}</style>
<main><p>위탁 출력 · 최신 R3 수정안</p><h1>왼쪽으로 열리고,<br>바닥 통로에 수납되는 한 장의 덮개.</h1>
<div class="meta"><span>255 ×324 ×129mm</span><span>계량 기능 유지</span><span>물품1.2kg 설계</span><span>직접 승강54mm</span><span>STL14종 ·138개</span></div>
<div class="card"><img src="preview/00_overview.png" alt="닫힘, 완전 열림, 왼쪽 위아래 구동부, 바닥 수납 CAD"><p>기존 분절 슬라이드 원리로 상단에서 왼쪽 벽을 지나 바닥으로 이동합니다. 오른쪽 구동부와 수납 레일은 정리하고 잠금장치 설치 공간을 마련했습니다.</p></div>
<h2>동작 미리보기</h2><div class="card"><img src="preview/05_internal_motion.gif" alt="한 장의 덮개가 왼쪽으로 열려 바닥에 들어간 뒤 적재판이 올라오는 실제 CAD 동작"><p>전면 절개는 내부 설명용입니다. 재생시간은 실제 작동 속도가 아닙니다.</p></div>
<div class="card"><h2>크기와 적재 공간</h2><p>이전 H140보다11mm 낮췄습니다. 닫힌 적재 높이는 약45.1mm, 모서리 회피부를 제외한 사각 공간은213.5 ×277.5mm입니다. 무게 측정용 센서를 유지하면서 삼각형 승강 기구와 중간 고정 데크를 제거했습니다.</p><img src="preview/06_open_floor_down.png" alt="덮개가 열린 상태의 하강 적재 공간"></div>
<h2>출력 파일</h2><p>mm · 배율100% · 아래14종 총138개. 모터·회로·금속 부품은 출력 수량에서 제외합니다.</p>
<div class="card wide"><table><thead><tr><th>ID</th><th>부품</th><th>수량</th><th>출력 방향 크기mm</th><th>파일</th></tr></thead><tbody>{html_rows}</tbody></table></div>
<p><a href="PRINT_LIST.csv">출력 수량 CSV</a> · <a href="PURCHASED_HARDWARE.csv">구매품 CSV</a> · <a href="FABRICATION_LIST.csv">금속·판재 가공표</a> · <a href="README_업체전달서.md">상세 전달서</a></p>
<div class="card note"><strong>업체가 확인할 부분</strong><p>잠금장치는 고정면과 예비홀까지 반영했습니다. 장치 모델에 따른 걸쇠와 구동 회로는 별도입니다. 승강 모터는 나사축75.3mm 주문가공이 필요하며 초기 시험 속도는1mm/s입니다. 회로·펌웨어, 실제 하중·공차·마찰·내구 시험은 포함하지 않았습니다.</p><a href="FIT_TEST_ONLY/T01_short_hinge_slat.stl">힌지 맞춤 시험편</a> · <a href="FIT_TEST_ONLY/READ_FIRST.txt">시험 안내</a></div>
<div class="card"><strong>CAD 확인 완료</strong><p>출력 STL14종과240개 동작 위치 검사 통과. 두 작동 바닥은 유지하고 그 아래에9mm 덮개 통로를 두었습니다. 적재판은 실제 바닥 기준75mm에서129mm까지 올라옵니다. 실물 구동 성능은 시험 전입니다.</p><a href="validation/geometry.json">기하 검사</a> · <a href="validation/engineering.json">하중·추력 검토 가정</a> · <a href="reference/r3_single_left_floor_return.blend">전체 조립 Blender</a> · <a href="printed_parts_only.blend">출력품만 Blender</a></div>
<details><summary>전체 제작·조립 전달서 펼치기</summary><pre>{html.escape(readme)}</pre></details></main></html>'''
(OUT/'업체전달서.html').write_text(page,encoding='utf-8')
(ROOT/'README.md').write_text('# R3 한쪽 개폐·바닥 수납 H129\n\n외형255 ×324 ×129mm. 덮개 한 장이 왼쪽 위·아래 구동부를 거쳐 바닥 통로로 수납됩니다. 무게 측정 유지, 물품1.2kg 설계 기준, 직접 승강54mm.\n\n[STL ZIP]('+ZIP_NAME+'.zip) · [동작 미리보기·업체 전달서](print_ready/업체전달서.html) · [출력14종·총138개](print_ready/PRINT_LIST.csv)\n\n잠금장치는 체결부까지 반영했습니다. 회로·펌웨어 및 실물 하중·구동 시험은 별도입니다. 이전 H140와 기존 R3 파일은 보존했습니다.\n',encoding='utf-8')
inventory=[{'file':p.relative_to(OUT).as_posix(),'sha256':hashlib.sha256(p.read_bytes()).hexdigest(),'bytes':p.stat().st_size} for p in sorted(OUT.rglob('*')) if p.is_file() and p.name!='DELIVERY_FILES_SHA256.json']
(OUT/'DELIVERY_FILES_SHA256.json').write_text(json.dumps(inventory,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
with zipfile.ZipFile(ROOT/(ZIP_NAME+'.zip'),'w',compression=zipfile.ZIP_DEFLATED,compresslevel=6) as archive:
    for path in sorted(OUT.rglob('*')):
        if path.is_file():archive.write(path,ZIP_NAME+'/'+path.relative_to(OUT).as_posix())
print('PACKAGED',ZIP_NAME,'files',len(inventory)+1,'printed',quantity,flush=True)
