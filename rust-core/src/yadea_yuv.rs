//! Direct-buffer YUV 4:2:0 to NV21 packing for the Yadea JPEG bridge.
use jni::objects::{JByteBuffer, JClass, JObject};
use jni::sys::{jbyteArray, jint};
use jni::JNIEnv;

struct Plane<'a> {
    bytes: &'a [u8],
    base: usize,
    row_stride: usize,
    pixel_stride: usize,
}

impl Plane<'_> {
    fn sample(&self, row: usize, column: usize) -> Option<u8> {
        let index = self.base
            .checked_add(row.checked_mul(self.row_stride)?)?
            .checked_add(column.checked_mul(self.pixel_stride)?)?;
        self.bytes.get(index).copied()
    }
}

fn pack_nv21(
    left: usize,
    top: usize,
    width: usize,
    height: usize,
    y: Plane<'_>,
    u: Plane<'_>,
    v: Plane<'_>,
) -> Option<Vec<u8>> {
    if width == 0 || height == 0 || width % 2 != 0 || height % 2 != 0 {
        return None;
    }
    let pixels = width.checked_mul(height)?;
    let mut output = vec![0u8; pixels.checked_add(pixels / 2)?];

    let mut destination = 0usize;
    for row in 0..height {
        let source_row = top.checked_add(row)?;
        if y.pixel_stride == 1 {
            let start = y.base
                .checked_add(source_row.checked_mul(y.row_stride)?)?
                .checked_add(left)?;
            let copied = y.bytes.get(start..start.checked_add(width)?)?;
            output[destination..destination + width].copy_from_slice(copied);
        } else {
            for column in 0..width {
                output[destination + column] = y.sample(source_row, left + column)?;
            }
        }
        destination += width;
    }

    let chroma_width = width / 2;
    for row in 0..height / 2 {
        let source_row = top / 2 + row;
        let source_column = left / 2;
        for column in 0..chroma_width {
            output[destination] = v.sample(source_row, source_column + column)?;
            output[destination + 1] = u.sample(source_row, source_column + column)?;
            destination += 2;
        }
    }
    Some(output)
}

fn direct_buffer(env: &JNIEnv, value: JObject) -> Option<(*mut u8, usize)> {
    let buffer = JByteBuffer::from(value);
    let address = env.get_direct_buffer_address(&buffer).ok()?;
    let capacity = env.get_direct_buffer_capacity(&buffer).ok()?;
    if address.is_null() || capacity == 0 {
        return None;
    }
    Some((address, capacity))
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativePackNv21(
    env: JNIEnv,
    _class: JClass,
    y_buffer: JObject,
    y_base: jint,
    u_buffer: JObject,
    u_base: jint,
    v_buffer: JObject,
    v_base: jint,
    left: jint,
    top: jint,
    width: jint,
    height: jint,
    y_row_stride: jint,
    y_pixel_stride: jint,
    u_row_stride: jint,
    u_pixel_stride: jint,
    v_row_stride: jint,
    v_pixel_stride: jint,
) -> jbyteArray {
    if !(2..=4096).contains(&width)
        || !(2..=4096).contains(&height)
        || left < 0
        || top < 0
        || y_base < 0
        || u_base < 0
        || v_base < 0
        || y_row_stride <= 0
        || y_pixel_stride <= 0
        || u_row_stride <= 0
        || u_pixel_stride <= 0
        || v_row_stride <= 0
        || v_pixel_stride <= 0
    {
        return std::ptr::null_mut();
    }
    let Some((y_address, y_capacity)) = direct_buffer(&env, y_buffer) else {
        return std::ptr::null_mut();
    };
    let Some((u_address, u_capacity)) = direct_buffer(&env, u_buffer) else {
        return std::ptr::null_mut();
    };
    let Some((v_address, v_capacity)) = direct_buffer(&env, v_buffer) else {
        return std::ptr::null_mut();
    };
    let y = unsafe { std::slice::from_raw_parts(y_address, y_capacity) };
    let u = unsafe { std::slice::from_raw_parts(u_address, u_capacity) };
    let v = unsafe { std::slice::from_raw_parts(v_address, v_capacity) };
    let packed = pack_nv21(
        left as usize,
        top as usize,
        width as usize,
        height as usize,
        Plane { bytes: y, base: y_base as usize, row_stride: y_row_stride as usize, pixel_stride: y_pixel_stride as usize },
        Plane { bytes: u, base: u_base as usize, row_stride: u_row_stride as usize, pixel_stride: u_pixel_stride as usize },
        Plane { bytes: v, base: v_base as usize, row_stride: v_row_stride as usize, pixel_stride: v_pixel_stride as usize },
    );
    match packed {
        Some(bytes) => env.byte_array_from_slice(&bytes)
            .map(|array| array.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn packs_vu_interleaving_and_row_padding() {
        let y = [1, 2, 9, 9, 3, 4, 9, 9];
        let u = [10, 11, 20, 21];
        let v = [40, 41, 50, 51];
        let packed = pack_nv21(
            0, 0, 2, 2,
            Plane { bytes: &y, base: 0, row_stride: 4, pixel_stride: 1 },
            Plane { bytes: &u, base: 0, row_stride: 2, pixel_stride: 1 },
            Plane { bytes: &v, base: 0, row_stride: 2, pixel_stride: 1 },
        ).unwrap();
        assert_eq!(packed, [1, 2, 3, 4, 40, 10]);
    }

    #[test]
    fn packs_semi_planar_pixel_stride_two() {
        let y = [1, 2, 3, 4];
        let u = [0, 0, 10, 0, 11, 0, 0, 0];
        let v = [0, 0, 40, 0, 41, 0, 0, 0];
        let packed = pack_nv21(
            0, 0, 2, 2,
            Plane { bytes: &y, base: 0, row_stride: 2, pixel_stride: 1 },
            Plane { bytes: &u, base: 2, row_stride: 4, pixel_stride: 2 },
            Plane { bytes: &v, base: 2, row_stride: 4, pixel_stride: 2 },
        ).unwrap();
        assert_eq!(packed, [1, 2, 3, 4, 40, 10]);
    }
}
