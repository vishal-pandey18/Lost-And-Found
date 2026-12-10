import { useEffect, useState, useCallback } from "react";
import { Link } from "react-router-dom";
import { searchItems } from "../services/itemService";
import { getCategories } from "../services/categoryService";
import { useDocumentTitle } from "../hooks/useDocumentTitle";
import { getErrorMessage } from "../utils/errorMessage";
import ItemCard from "../components/ItemCard";
import ItemFilterBar from "../components/ItemFilterBar";
import Pagination from "../components/Pagination";
import Spinner from "../components/Spinner";
import Button from "../components/Button";

export default function ItemsListPage() {
  const [categories, setCategories] = useState([]);
  const [filters, setFilters] = useState({});
  const [page, setPageState] = useState(null);
  const [pageNumber, setPageNumber] = useState(0);
  const [searchText, setSearchText] = useState("");
  const [debouncedQuery, setDebouncedQuery] = useState("");
  const [isLoading, setIsLoading] = useState(true);
  const [loadError, setLoadError] = useState(null);

  useDocumentTitle("Browse Items");

  useEffect(() => {
    getCategories()
      .then(({ data }) => setCategories(data))
      .catch(() => {
        /* category list is a filter convenience - fail silently, filters still work without it */
      });
  }, []);

  useEffect(() => {
    const timer = setTimeout(() => {
      const trimmed = searchText.trim();
      setDebouncedQuery((prev) => {
        if (prev !== trimmed) {
          setPageNumber(0);
        }
        return trimmed;
      });
    }, 350);
    return () => clearTimeout(timer);
  }, [searchText]);

  const loadItems = useCallback(() => {
    setIsLoading(true);
    setLoadError(null);
    searchItems({ ...filters, query: debouncedQuery, page: pageNumber, size: 12 })
      .then(({ data }) => setPageState(data))
      .catch((err) => setLoadError(getErrorMessage(err)))
      .finally(() => setIsLoading(false));
  }, [filters, debouncedQuery, pageNumber]);

  useEffect(() => {
    loadItems();
  }, [loadItems]);

  function handleFilterChange(next) {
    setFilters(next);
    setPageNumber(0);
  }

  function handleSearchSubmit(e) {
    e.preventDefault();
    const trimmed = searchText.trim();
    if (trimmed !== debouncedQuery) {
      setPageNumber(0);
      setDebouncedQuery(trimmed);
    }
  }

  function handleClearSearch() {
    setSearchText("");
    if (debouncedQuery !== "") {
      setPageNumber(0);
      setDebouncedQuery("");
    }
  }

  const visibleItems = page?.content || [];

  return (
    <div className="page">
      <div className="page-header-row">
        <div>
          <h1 className="page-title">Browse Items</h1>
          <p className="page-subtitle">
            Describe what you lost or found in plain language — search matches by meaning.
          </p>
        </div>
        <Link to="/items/new">
          <Button variant="primary">Report an item</Button>
        </Link>
      </div>

      <div className="list-controls">
        <form className="search-input-wrap" onSubmit={handleSearchSubmit}>
          <input
            type="text"
            className="form-input search-input"
            placeholder="Semantic search (e.g. 'dark leather billfold near library')..."
            value={searchText}
            onChange={(e) => setSearchText(e.target.value)}
            aria-label="Semantic search items"
          />
          {searchText && (
            <button
              type="button"
              className="search-clear-btn"
              onClick={handleClearSearch}
              aria-label="Clear search"
            >
              ×
            </button>
          )}
        </form>
        <ItemFilterBar filters={filters} categories={categories} onChange={handleFilterChange} />
      </div>

      {isLoading && (
        <div className="page-loading">
          <Spinner />
        </div>
      )}

      {!isLoading && loadError && (
        <div className="empty-state">
          <p className="empty-state-title">Couldn't load items</p>
          <p className="empty-state-text">{loadError}</p>
          <Button variant="secondary" onClick={loadItems}>
            Retry
          </Button>
        </div>
      )}

      {!isLoading && !loadError && visibleItems.length === 0 && (
        <div className="empty-state">
          <p className="empty-state-title">No items found</p>
          <p className="empty-state-text">
            {debouncedQuery
              ? "No semantically similar items matched your description. Try broader terms or clear filters."
              : "Try adjusting your filters or search."}
          </p>
        </div>
      )}

      {!isLoading && !loadError && visibleItems.length > 0 && (
        <>
          <div className="item-grid">
            {visibleItems.map((item) => (
              <ItemCard key={item.id} item={item} />
            ))}
          </div>
          <Pagination page={page} onPageChange={setPageNumber} />
        </>
      )}
    </div>
  );
}
