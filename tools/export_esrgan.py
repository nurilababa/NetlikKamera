"""Real-ESRGAN (realesr-general-x4v3) modelini ONNX'e çevirir.

Kullanım: python export_esrgan.py x4v3.pth [wdn.pth|-] cikti.onnx
wdn modeli verilirse iki model yarı yarıya karıştırılır (Real-ESRGAN'ın
"denoise strength 0.5" ayarı): telefon fotoğraflarındaki gürültüyü temizlerken
dokuyu da korur.
"""
import sys

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F


class SRVGGNetCompact(nn.Module):
    def __init__(self, num_in_ch=3, num_out_ch=3, num_feat=64, num_conv=32, upscale=4):
        super().__init__()
        self.upscale = upscale
        self.body = nn.ModuleList()
        self.body.append(nn.Conv2d(num_in_ch, num_feat, 3, 1, 1))
        self.body.append(nn.PReLU(num_parameters=num_feat))
        for _ in range(num_conv):
            self.body.append(nn.Conv2d(num_feat, num_feat, 3, 1, 1))
            self.body.append(nn.PReLU(num_parameters=num_feat))
        self.body.append(nn.Conv2d(num_feat, num_out_ch * upscale * upscale, 3, 1, 1))
        self.upsampler = nn.PixelShuffle(upscale)

    def forward(self, x):
        out = x
        for m in self.body:
            out = m(out)
        out = self.upsampler(out)
        base = F.interpolate(x, scale_factor=self.upscale, mode="nearest")
        return out + base


def load(path):
    sd = torch.load(path, map_location="cpu", weights_only=False)
    for key in ("params_ema", "params"):
        if key in sd:
            return sd[key]
    return sd


def main():
    main_path, wdn_path, out_path = sys.argv[1], sys.argv[2], sys.argv[3]
    sd = load(main_path)
    if wdn_path != "-":
        sd2 = load(wdn_path)
        sd = {k: 0.5 * v + 0.5 * sd2[k] for k, v in sd.items()}
        print("x4v3 + wdn modelleri %50 karıştırıldı")
    model = SRVGGNetCompact()
    model.load_state_dict(sd, strict=True)
    model.eval()

    dummy = torch.rand(1, 3, 64, 64)
    kwargs = dict(
        input_names=["input"], output_names=["output"],
        dynamic_axes={"input": {2: "h", 3: "w"}, "output": {2: "h4", 3: "w4"}},
        opset_version=17,
    )
    try:
        torch.onnx.export(model, dummy, out_path, dynamo=False, **kwargs)
    except TypeError:
        torch.onnx.export(model, dummy, out_path, **kwargs)

    # Doğrulama: ONNX çıktısı PyTorch ile aynı mı?
    import onnxruntime as ort
    sess = ort.InferenceSession(out_path, providers=["CPUExecutionProvider"])
    x = torch.rand(1, 3, 40, 56)
    with torch.no_grad():
        ref = model(x).numpy()
    got = sess.run(None, {"input": x.numpy()})[0]
    assert got.shape == (1, 3, 160, 224), got.shape
    diff = float(np.abs(got - ref).max())
    print("ONNX kontrol: şekil", got.shape, "en büyük fark", diff)
    assert diff < 1e-3, diff


if __name__ == "__main__":
    main()
