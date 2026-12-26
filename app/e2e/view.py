"""The 360 view worked out on the computer, to hold the phones' own drawing against.

make:  view.py make around.png sharp.png          draws the sharp picture the test camera sends
marker: view.py marker sharp.png yaw pitch         reads where a sharp picture says it was taken from
check: view.py check shot.png "<aim text>" around.png sharp.png|-  compares a screenshot; prints how alike they are
"""
import re
import sys

import numpy as np
from PIL import Image

STRIP = 1 / 40
SHARP = dict(yaw_steps=2304, pitch_steps=1137, fov_steps=60, size=(960, 720))  # to the right and a little up


def ways(w, h, tan_x, tan_y, yaw, pitch):
    x, y = np.meshgrid(((np.arange(w) + .5) / w * 2 - 1) * tan_x, (1 - (np.arange(h) + .5) / h * 2) * tan_y)
    d = np.stack([x, y, -np.ones_like(x)])
    d /= np.linalg.norm(d, axis=0)
    c, s = np.cos(pitch), np.sin(pitch)
    d = np.stack([d[0], d[1] * c - d[2] * s, d[1] * s + d[2] * c])
    c, s = np.cos(yaw), np.sin(yaw)
    return np.stack([d[0] * c - d[2] * s, d[1], d[0] * s + d[2] * c])


def around(picture, d):
    h, w = picture.shape[:2]
    u = (np.arctan2(d[0], -d[2]) / (2 * np.pi) + .5) * w
    v = (.5 - np.arcsin(np.clip(d[1], -1, 1)) / np.pi) * h
    return picture[np.clip(v.astype(int), 0, h - 1), u.astype(int) % w]


def sharp_place():
    yaw = SHARP['yaw_steps'] / 4096 * 2 * np.pi - np.pi
    pitch = SHARP['pitch_steps'] / 2047 * np.pi - np.pi / 2
    return yaw, pitch, np.tan(np.radians(SHARP['fov_steps'] + 20) / 2)


def tint(rgb):
    return np.clip(rgb * [.6, 1, .6] + [0, 40, 0], 0, 255)  # greener, so that it shows where it is laid


def make(source, target):
    picture = np.asarray(Image.open(source).convert('RGB')).astype(float)
    w, h = SHARP['size']
    top = round(h * STRIP)
    yaw, pitch, tan_x = sharp_place()
    seen = tint(around(picture, ways(w, h - top, tan_x, tan_x * h * (1 - STRIP) / w, yaw, pitch)))
    blocks = SHARP['yaw_steps'] << 20 | SHARP['pitch_steps'] << 9 | SHARP['fov_steps'] << 2
    blocks |= (1 ^ bin(blocks >> 20).count('1') % 2) << 1
    blocks |= 1 ^ bin(blocks >> 2 & 0x3FFFF).count('1') % 2
    lit = np.array([blocks >> (31 - n) & 1 for n in range(32)]) * 255
    strip = np.repeat(np.repeat(lit, w // 32)[None, :, None], top, 0).repeat(3, 2)
    Image.fromarray(np.concatenate([strip, seen]).astype('uint8')).save(target)


def expected(picture, w, h, yaw, pitch, fov, with_sharp):
    tan_y = np.tan(np.radians(fov) / 2)
    d = ways(w, h, tan_y * w / h, tan_y, yaw, pitch)
    seen = around(picture, d).astype(float)
    if with_sharp:
        s_yaw, s_pitch, tan_x = sharp_place()
        c, s = np.cos(s_yaw), np.sin(s_yaw)
        e = np.stack([d[0] * c + d[2] * s, d[1], -d[0] * s + d[2] * c])
        c, s = np.cos(s_pitch), np.sin(s_pitch)
        e = np.stack([e[0], e[1] * c + e[2] * s, -e[1] * s + e[2] * c])
        tan_up = tan_x * SHARP['size'][1] * (1 - STRIP) / SHARP['size'][0]
        with np.errstate(divide='ignore', invalid='ignore'):
            edge = np.maximum(abs(e[0] / -e[2] / tan_x), abs(e[1] / -e[2] / tan_up))
        t = np.clip((edge - .88) / .12, 0, 1)
        much = np.where(e[2] < -.001, 1 - t * t * (3 - 2 * t), 0)[..., None]
        seen = seen * (1 - much) + tint(seen) * much
    return seen


def alike(a, b):
    a, b = a - a.mean(), b - b.mean()
    return float((a * b).sum() / np.sqrt((a * a).sum() * (b * b).sum()))


def check(shot, aim, source, sharp):
    yaw, pitch, fov = (float(n) for n in re.search(r'yaw (\S+) pitch (\S+) fov (\S+)', aim).groups())
    picture = np.asarray(Image.open(source).convert('RGB'))
    seen = Image.open(shot).convert('RGB')
    small = (seen.width // 3, seen.height // 3)
    shown = np.asarray(seen.resize(small, Image.BOX)).astype(float)
    w, h = small
    part = np.s_[int(h * .22):int(h * .72), :]  # clear of the words, tiles and buttons
    best = {name: alike(expected(picture, w, h, yaw + dy, pitch + dp, fov, sharp != '-')[part], shown[part])
            for name, (dy, dp) in {'here': (0, 0), 'left': (-.1, 0), 'right': (.1, 0), 'down': (0, -.1), 'up': (0, .1)}.items()}
    without = alike(expected(picture, w, h, yaw, pitch, fov, sharp == '-')[part], shown[part])
    # Right, if it looks as it should and clearly more so than a small turn away from there. (Stretched, the small picture
    # is soft. Where the sharp one is out of sight, leaving it out changes nothing.)
    good = best['here'] > .8 and all(best['here'] > one + .1 for name, one in best.items() if name != 'here') and best['here'] >= without - 1e-6
    print(('GOOD' if good else 'WRONG'), {k: round(v, 3) for k, v in best.items()}, 'other way about the sharp picture:', round(without, 3))
    return good


def marker(shot, yaw, pitch):
    """Reads where a sharp picture says it was taken from, as the apps do."""
    seen = np.asarray(Image.open(shot).convert('L'))
    h, w = seen.shape
    lit = [int(seen[int(h * STRIP / 2), int((n + .5) / 32 * w)] > 127) for n in range(32)]
    number = lambda a, b: int(''.join(map(str, lit[a:b])), 2)
    whole = lit[30] == 1 ^ sum(lit[:12]) % 2 and lit[31] == 1 ^ sum(lit[12:30]) % 2
    at = number(0, 12) / 4096 * 2 * np.pi - np.pi, number(12, 23) / 2047 * np.pi - np.pi / 2
    good = whole and abs(at[0] - float(yaw)) < .01 and abs(at[1] - float(pitch)) < .01
    print('GOOD' if good else 'WRONG', f'sharp part {w}x{h}, taken from yaw {at[0]:.3f} pitch {at[1]:.3f}, checks {whole}')
    return good


if __name__ == '__main__':
    if sys.argv[1] == 'make':
        make(*sys.argv[2:])
    elif sys.argv[1] == 'marker':
        sys.exit(0 if marker(*sys.argv[2:]) else 1)
    else:
        sys.exit(0 if check(*sys.argv[2:]) else 1)
