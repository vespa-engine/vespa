// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/searchlib/common/bitvectoriterator.h>
#include <vespa/searchlib/fef/termfieldmatchdata.h>
#include <vespa/searchlib/fef/termfieldmatchdataarray.h>
#include <vespa/searchlib/queryeval/andsearch.h>
#include <vespa/searchlib/queryeval/emptysearch.h>
#include <vespa/searchlib/queryeval/multibitvectoriterator.h>
#include <vespa/searchlib/queryeval/orsearch.h>

#include <cstdlib>

#include <vespa/log/logf.h>
LOG_SETUP("multibitvectoriterator_test");

using namespace search::queryeval;
using namespace search::fef;
using namespace search;

//-----------------------------------------------------------------------------

struct Fixture {
    void benchmark();
    template <typename T> void testSearch(bool strict);
    void searchAndCompare(SearchIterator::UP s, uint32_t docIdLimit);
    void setup();
    std::vector<BitVector::UP> _bvs;
    uint32_t                   _numSearch;
    uint32_t                   _numDocs;
    bool                       _strict;
    bool                       _optimize;
    std::string                _type;
    std::vector<int>           _fillLimits;

    Fixture(int argc, char** argv) {
        _type = argv[1];
        _strict = std::string(argv[2]) == std::string("strict");
        _optimize = std::string(argv[3]) == std::string("optimize");
        _numSearch = strtoul(argv[4], nullptr, 0);
        _numDocs = strtoul(argv[5], nullptr, 0);
        for (int i(6); i < argc; i++) {
            _fillLimits.push_back((RAND_MAX / 100) * strtoul(argv[i], nullptr, 0));
        }
    }
    ~Fixture();
};
Fixture::~Fixture() = default;

void Fixture::setup() {
    for (size_t i(0); i < _fillLimits.size(); i++) {
        _bvs.push_back(BitVector::create(_numDocs));
        BitVector& bv(*_bvs.back());
        for (size_t j(0); j < bv.size(); j++) {
            int r = rand();
            if (r < _fillLimits[i]) {
                bv.setBit(j);
            }
        }
        bv.invalidateCachedCount();
        LOGF(info, "Filled bitvector {} with {} bits", i, bv.countTrueBits());
    }
}

using H = std::vector<uint32_t>;

H seek(SearchIterator& s, uint32_t docIdLimit) {
    H h;
    for (uint32_t docId(0); docId < docIdLimit;) {
        if (s.seek(docId)) {
            h.push_back(docId);
            docId++;
        } else {
            if (s.getDocId() > docId) {
                docId = s.getDocId();
            } else {
                docId++;
            }
        }
        // printf("docId = %u\n", docId);
    }
    return h;
}

void Fixture::benchmark() {
    if (_type == "and") {
        LOGF(info, "Testing 'and'");
        for (size_t i(0); i < _numSearch; i++) {
            testSearch<AndSearch>(_strict);
        }
    } else {
        LOGF(info, "Testing 'or'");
        for (size_t i(0); i < _numSearch; i++) {
            testSearch<OrSearch>(_strict);
        }
    }
}

template <typename T> void Fixture::testSearch(bool strict) {
    TermFieldMatchData    tfmd;
    MultiSearch::Children andd;
    for (size_t i(0); i < _bvs.size(); i++) {
        andd.push_back(BitVectorIterator::create(_bvs[i].get(), tfmd, strict, false));
    }
    SearchIterator::UP s = T::create(std::move(andd), strict);
    if (_optimize) {
        LOGF(info, "Optimizing iterator");
        s = MultiBitVectorIteratorBase::optimize(std::move(s));
    }
    H h = seek(*s, _numDocs);
    LOGF(info, "Found {} hits", h.size());
}

int main(int argc, char** argv) {
    if (argc < 6) {
        LOGF(info,
             "{} <'and/or'> <'strict/no-strict'> <'optimize/no-optimize> <numsearch> <numdocs> <fill 1> [<fill N>]",
             argv[0]);
        exit(1);
    }
    Fixture fixture(argc, argv);
    LOGF(info, "Start setup of '{}' isearch with {} vectors with {} documents", fixture._type,
         fixture._fillLimits.size(), fixture._numDocs);
    fixture.setup();
    LOGF(info, "Start benchmark");
    fixture.benchmark();
    LOGF(info, "Done benchmark");
    return 0;
}
