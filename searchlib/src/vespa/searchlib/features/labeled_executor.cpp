// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "labeled_executor.h"

#include "bm25_utils.h"

#include <vespa/eval/eval/cell_type.h>
#include <vespa/searchlib/fef/matchdata.h>
#include <vespa/searchlib/fef/termfieldmatchdata.h>
#include <vespa/searchlib/tensor/fast_value_view.h>
#include <vespa/vespalib/util/typify.h>

#include <vespa/vespalib/stllike/hash_map.hpp>

namespace search::features {

using search::tensor::FastValueView;
using vespalib::SharedStringRepo;
using vespalib::eval::TypedCells;
using vespalib::eval::TypifyCellType;

namespace {

struct InitializeCells {
    template <typename CT, typename VCT> static void invoke(VCT& cells) { cells = std::vector<CT>(); }
};

} // namespace

struct LabeledExecutor::BuildCells {
    template <typename CT> static TypedCells invoke(LabeledExecutor& self) {
        auto& cells = std::get<std::vector<CT>>(self._view_cells);
        cells.clear();
        for (const auto& [address, cell] : self._cells) {
            for (size_t i = 0; i < self._num_dims; ++i) {
                self._view_labels.push_back(address[i]);
            }
            cells.push_back(static_cast<CT>(cell.value()));
        }
        return TypedCells(cells);
    }
};

LabeledExecutor::Setup::Setup()
    : variant(Variant::ITEM), num_dims(0), elem_pos(), entries(), bm25_scorers(), handles() {
}

LabeledExecutor::Setup::Setup(Setup&&) noexcept = default;
LabeledExecutor::Setup::~Setup() = default;

LabeledExecutor::LabeledExecutor(Setup setup, const vespalib::eval::Value& empty_output)
    : FeatureExecutor(),
      _variant(setup.variant),
      _num_dims(setup.num_dims),
      _elem_pos(setup.elem_pos),
      _entries(std::move(setup.entries)),
      _bm25_scorers(std::move(setup.bm25_scorers)),
      _handles(std::move(setup.handles)),
      _element_handles(),
      _cells(),
      _view_labels(),
      _view_cells(),
      _empty_output(empty_output),
      _output() {
    vespalib::typify_invoke<1, TypifyCellType, InitializeCells>(_empty_output.type().cell_type(), _view_cells);
}

LabeledExecutor::~LabeledExecutor() = default;

void LabeledExecutor::handle_bind_match_data(const fef::MatchData& match_data) {
    for (auto& entry : _entries) {
        entry.term.tfmd = match_data.resolveTermField(entry.term.handle);
    }
}

LabeledExecutor::Cell& LabeledExecutor::cell(const Entry& entry, uint32_t element) {
    if (!_elem_pos.has_value()) {
        return _cells[entry.address];
    }
    Address address = entry.address;
    auto    handle = SharedStringRepo::Handle::handle_from_number(element);
    address[_elem_pos.value()] = handle.id();
    size_t num_cells = _cells.size();
    Cell&  result = _cells[address];
    if (_cells.size() > num_cells) {
        // keep the element id alive as long as the cell refers to it
        _element_handles.push_back(std::move(handle));
    }
    return result;
}

void LabeledExecutor::execute_item(const Entry& entry) {
    const auto& tfmd = *entry.term.tfmd;
    if (auto raw_score = tfmd.getRawScore(); raw_score.has_value()) {
        // labeled() query item wrappers and operators like nearestNeighbor and sparseTensorWand give a raw
        // score instead of positions. A raw score has no element, so it is reported in element "0".
        cell(entry, 0).sum += raw_score.value();
        return;
    }
    if (entry.no_element_ids) {
        // A multi-value attribute without element ids in its match data: skipped, rather than reported in a
        // wrong element.
        return;
    }
    if (!_elem_pos.has_value() || tfmd.begin() == tfmd.end()) {
        // Without position data we only know that the field matched, which is reported as a match in
        // element "0". Note that this is also done for multi-value index fields without position data
        // (e.g. matched by a bitvector), where the match may actually be in another element.
        cell(entry, 0).matched = true;
        return;
    }
    for (const auto& pos : tfmd) {
        cell(entry, pos.getElementId()).matched = true;
    }
}

double LabeledExecutor::bm25_score(const Entry& entry, uint32_t num_occs, uint32_t length) const noexcept {
    return _bm25_scorers[entry.bm25_scorer].score(entry.term, num_occs, length);
}

void LabeledExecutor::execute_bm25(const Entry& entry) {
    const auto& tfmd = *entry.term.tfmd;
    if (tfmd.getRawScore().has_value()) {
        // A raw score (e.g. from a geoLocation searching a position field in streaming search) means that
        // there are no text occurrences to score.
        return;
    }
    if (!_elem_pos.has_value()) {
        auto num_occs = tfmd.getNumOccs();
        // Interleaved features are missing: assume 1 occurrence and average field length.
        double score =
            (num_occs == 0) ? entry.term.degraded_score : bm25_score(entry, num_occs, tfmd.getFieldLength());
        cell(entry, 0).sum += score;
        return;
    }
    // Positions are ordered by element id; score each element with its own length. Only fields with
    // position data get a score per element: a match without positions gives no cells.
    uint32_t element = 0;
    uint32_t element_length = 0;
    uint32_t num_occs = 0;
    for (const auto& pos : tfmd) {
        if (num_occs > 0 && element == pos.getElementId()) {
            ++num_occs;
        } else {
            if (num_occs > 0) {
                cell(entry, element).sum += bm25_score(entry, num_occs, element_length);
            }
            num_occs = 1;
            element = pos.getElementId();
            element_length = pos.getElementLen();
        }
    }
    if (num_occs > 0) {
        cell(entry, element).sum += bm25_score(entry, num_occs, element_length);
    }
}

void LabeledExecutor::execute(uint32_t doc_id) {
    _cells.clear();
    _element_handles.clear();
    for (const auto& entry : _entries) {
        if (!entry.term.tfmd->has_ranking_data(doc_id)) {
            continue;
        }
        if (_variant == Variant::ITEM) {
            execute_item(entry);
        } else {
            execute_bm25(entry);
        }
    }
    if (_cells.empty()) {
        outputs().set_object(0, _empty_output);
        return;
    }
    _view_labels.clear();
    auto cells = vespalib::typify_invoke<1, TypifyCellType, BuildCells>(_empty_output.type().cell_type(), *this);
    _output = std::make_unique<FastValueView>(_empty_output.type(), _view_labels, cells, _num_dims, _cells.size());
    outputs().set_object(0, *_output);
}

} // namespace search::features
