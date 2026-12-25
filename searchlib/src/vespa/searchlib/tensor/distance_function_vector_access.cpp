// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "distance_function_vector_access.h"

namespace search::tensor {

ImplicitQuantizedLhsDistanceFunctionVectorAccess::ImplicitQuantizedLhsDistanceFunctionVectorAccess(
    const vespalib::eval::TypedCells lhs, const size_t dimensions, const uint8_t bits, const uint64_t seed,
    const vespalib::quant::QuantMode quant_mode)
    : _quantizer(dimensions, bits, seed),
      _tmp_space(_quantizer.quantized_size()),
      _lhs(_tmp_space.mutable_lhs_buf()) {
    CHECK(lhs.size == _quantizer.dimensions());
    auto out_as_u8 = std::span(reinterpret_cast<uint8_t*>(_tmp_space.mutable_lhs_buf().data()), quantized_size());
    if (lhs.check_type<float>()) {
        _quantizer.quantize(lhs.unsafe_typify<float>(), out_as_u8, quant_mode);
    } else {
        // Quantization only works on float32 inputs, so temporarily convert query cells
        TemporaryVectorStore<float> tmp_float_store(lhs.size);
        const auto                  lhs_as_f32 = tmp_float_store.storeLhs(lhs);
        _quantizer.quantize(lhs_as_f32, out_as_u8, quant_mode);
    }
}

ImplicitQuantizedLhsDistanceFunctionVectorAccess::~ImplicitQuantizedLhsDistanceFunctionVectorAccess() = default;

} // namespace search::tensor
