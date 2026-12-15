"""Compact purchased miter gears keep lid motors in the front band.

SDP/SI A 1B 4MY06020: module .6, 20 teeth, 12 mm PCD, 12.8 mm OD,
4 H8 bore, 7 mm hub, 3 mm hub projection, 6.4 mm length, 10 mm
mounting distance. Gear meshes below are rotational clearance envelopes,
not manufacturing teeth. Housing checks use these conservative envelopes.
"""
import math
import manifold3d as md
import numpy as np
from mathutils import Matrix

APEX_Y = 12.75
GEAR_BACK_Y = APEX_Y-10

def gear_envelope(cylinder):
    # Nominal hub and a conservative revolved envelope of the tooth face.
    solid = cylinder((0, 0, 0), 3.5, 3)
    solid += md.Manifold.cylinder(1.4, 4.8, 6.4, 96).rotate((-90, 0, 0)).translate((0, 3, 0))
    solid += md.Manifold.cylinder(2, 6.4, 4.4, 96).rotate((-90, 0, 0)).translate((0, 4.4, 0))
    solid -= cylinder((0, -.1, 0), 2, 6.6)
    return solid

def housing(cx, cz, side, box, cylinder):
    # Construct in left-hand layout then reflect the right module.
    solid = box((-4, 7, cz-8), (41.35, 19.5, cz-6.4))
    solid += box((10.25, 7, cz-7), (12.25, 19.5, cz+7))
    solid += box((35, 7.5, cz-6.4), (41.35, 18.1, cz-6.1))
    # Rear shaft support: 4 x 5.5 x 4 mm igus sleeve in a blind-ended seat.
    solid += box((-4, 13.75, cz-8), (3.3, 19.5, cz+4))
    solid -= cylinder((0, 14.9, cz), 2.75, 4.1)
    solid -= cylinder((0, 13.5, cz), 2.2, 6.1)
    solid -= cylinder((10, APEX_Y, cz), 1.7, 2.5, axis='X')
    for dz in (-4.5, 4.5):
        solid -= cylinder((10, APEX_Y, cz+dz), .9, 2.6, axis='X')
        solid -= cylinder((10.15, APEX_Y, cz+dz), 1.65, 1.2, axis='X')
    if side == 'right':
        solid = solid.mirror((1, 0, 0))
    return solid.translate((cx, 0, 0))

def clearance(cx, cz, side, box, cylinder):
    value = cylinder((cx, 5.65, cz), 6.8, 4.0)
    lo = cx+3.3 if side == 'left' else cx-10.1
    value += cylinder((lo, APEX_Y, cz), 6.8, 6.8, axis='X')
    # Clear the motor shaft tip as well as the gear envelope. Its 9mm shaft
    # reaches 0.05mm beyond the former cavity into the bushing support edge.
    shaft_lo=cx+3.0 if side=='left' else cx-12.6
    value += cylinder((shaft_lo,APEX_Y,cz),1.7,9.6,axis='X')
    # The back of the guide plate shares the motor band. Relieve its inner
    # face for the motor body, leaving the separate screw mounting face.
    motor_space = box((12.25, APEX_Y-5.3, cz-6.3), (41.65, APEX_Y+5.3, cz+6.3))
    if side == 'right':
        motor_space = motor_space.mirror((1, 0, 0))
    value += motor_space.translate((cx, 0, 0))
    return value

def install(side, cx, cz, sprocket, cylinder, box, mesh_of, object_from_mesh, label=None):
    tag=label or side
    rotation_z = math.pi/2 if side == 'left' else -math.pi/2
    direction = 1 if side == 'left' else -1
    output = object_from_mesh(f'S_{tag}_OUTPUT_MITER_ENVELOPE', mesh_of(gear_envelope(cylinder).translate((0, GEAR_BACK_Y, 0))), 'metal', False)
    output.parent = sprocket
    output['part'] = 'SDP/SI A 1B 4MY06020; rotational envelope, not actual teeth'
    output['gear_envelope'] = True
    input_gear = object_from_mesh(f'S_{tag}_INPUT_MITER_ENVELOPE', mesh_of(gear_envelope(cylinder)), 'metal', False)
    input_gear.location = (cx+direction*10, APEX_Y, cz)
    input_gear.rotation_euler.z = rotation_z
    input_gear['part'] = 'SDP/SI A 1B 4MY06020; rotational envelope, not actual teeth'
    input_gear['gear_envelope'] = True
    # Two radial M2 holes are final metal machining, specified in the BOM.
    shaft_shape = cylinder((0, 1, 0), 2, 18)
    shaft_shape ^= box((-2.1, .9, -2.1), (1.6, 19.1, 2.1))
    output_shaft = object_from_mesh(f'S_{tag}_OUTPUT_STEEL_SHAFT', mesh_of(shaft_shape), 'metal', False)
    output_shaft.parent = sprocket
    output_shaft['part'] = '4 mm steel shaft x 18 mm, local D-flat at x=1.6 mm'
    bush = cylinder((cx, 15, cz), 2.75, 4) - cylinder((cx, 14.9, cz), 2.02, 4.2)
    bushing = object_from_mesh(f'S_{tag}_SHAFT_BUSHING', mesh_of(bush), 'metal', False)
    bushing['part'] = 'igus GSM-0405-04: ID 4 / OD 5.5 / L 4 mm, housing fit finished after print'
    motor_face = cx+direction*12.25
    x0, x1 = sorted((motor_face, motor_face+direction*29.1))
    motor = object_from_mesh(f'S_{tag}_MOTOR_POLOLU_3046', mesh_of(box((x0, APEX_Y-5, cz-6), (x1, APEX_Y+5, cz+6))), 'metal', False)
    motor['part'] = 'Pololu #3046, rotated 90 degrees into the front band; 12 mm dimension vertical'
    shaft = cylinder((0, 0, 0), 1.5, 9)
    shaft ^= box((-2, -.1, -2), (2, 9.1, 1))
    motor_shaft = object_from_mesh(f'S_{tag}_MOTOR_D_SHAFT', mesh_of(shaft), 'metal', False)
    motor_shaft.location = (motor_face, APEX_Y, cz)
    motor_shaft.rotation_euler.z = rotation_z
    # 3-to-4 mm brass reducing sleeve; radial clearance hole aligns with the
    # input gear's M2 set screw so it bears directly on the motor's D-flat.
    adapter = cylinder((0, 2.25, 0), 1.99, 4.5) - cylinder((0, 2.15, 0), 1.51, 4.7)
    adapter -= cylinder((0, 3.75, 1), 1.05, 1.2, axis='Z')
    sleeve = object_from_mesh(f'S_{tag}_MOTOR_BRASS_REDUCER', mesh_of(adapter), 'metal', False)
    sleeve.parent = motor_shaft
    sleeve['part'] = 'Machined brass reducing sleeve: 4 OD / 3 ID x 4.5 mm, radial screw access'
    return input_gear, motor_shaft
