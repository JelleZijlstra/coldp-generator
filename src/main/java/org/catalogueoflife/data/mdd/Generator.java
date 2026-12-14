/*
 * Copyright 2011 Global Biodiversity Information Facility (GBIF)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.catalogueoflife.data.mdd;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.google.common.base.Preconditions;
import com.univocity.parsers.common.IterableResult;
import com.univocity.parsers.common.ParsingContext;
import com.univocity.parsers.common.record.Record;
import com.univocity.parsers.csv.CsvParser;
import org.catalogueoflife.data.utils.CsvUtils;
import life.catalogue.api.model.DOI;
import life.catalogue.api.util.ObjectUtils;
import life.catalogue.api.vocab.area.Gazetteer;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.common.io.CompressionUtil;
import life.catalogue.common.io.CsvWriter;
import life.catalogue.common.io.TermWriter;
import life.catalogue.common.io.UTF8IoUtils;
import org.apache.commons.lang3.StringUtils;
import org.catalogueoflife.data.AbstractColdpGenerator;
import org.catalogueoflife.data.GeneratorConfig;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.text.SimpleDateFormat;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

public class Generator extends AbstractColdpGenerator {
  private static final URI DOWNLOAD = URI.create("https://github.com/mammaldiversity/mammaldiversity.github.io/raw/refs/heads/master/assets/data/MDD.zip");

  private File fMeta;
  private File fSpecies;
  private File fSyn;
  private File fTypes;
  private int refID = 0;
  private LoadingCache<String, Integer> refCache = Caffeine.newBuilder()
          .maximumSize(10000)
          .build(this::refLookup);

  public Generator(GeneratorConfig cfg) throws IOException {
    super(cfg, true, Map.of("mdd.zip", DOWNLOAD));
  }

  @Override
  protected void prepare() throws Exception {
    /**
     * Figure our latest filenames:
     *
     * META_v2.1.csv
     * MDD_v2.1_6801species.csv
     * Species_Syn_v2.1.csv
     * TypeSpecimenMetadata_v2.1.csv
     */

    File dir = new File(sources, "mdd");
    CompressionUtil.decompressFile(dir, sourceFile("mdd.zip"));
    // Release archives can wrap the CSVs in an MDD directory.
    var nested = new File(dir, "MDD");
    if (nested.isDirectory()) dir = nested;
    for (var f : dir.listFiles()) {
      if (f.isFile() && f.getName().endsWith(".csv")) {
        if (f.getName().startsWith("META_")) {
          fMeta = f;
        } else if (f.getName().startsWith("MDD_")) {
          fSpecies = f;
        } else if (f.getName().startsWith("Species_Syn")) {
          fSyn = f;
        } else if (f.getName().startsWith("TypeSpecimen")) {
          fTypes = f;
        }
      }
    }
    Preconditions.checkNotNull(fMeta, "Missing file " + fMeta);
    Preconditions.checkNotNull(fSpecies, "Missing file " + fSpecies);
    Preconditions.checkNotNull(fSyn, "Missing file " + fSyn);
    Preconditions.checkNotNull(fTypes, "Missing file " + fTypes);
  }

  private @Nullable Integer refLookup(String citation) {
    if (citation == null) return null;

    try {
      refWriter.set(ColdpTerm.ID, ++refID);
      refWriter.set(ColdpTerm.citation, citation);
      refWriter.next();
    } catch (IOException e) {
        throw new RuntimeException(e);
    }
    return refID;
  }

  @Override
  protected void addData() throws Exception {
    // write just the NameUsage file
    newWriter(ColdpTerm.NameUsage, List.of(
      ColdpTerm.ID,
      ColdpTerm.parentID,
      ColdpTerm.status,
      ColdpTerm.nameStatus,
      ColdpTerm.rank,
      ColdpTerm.scientificName,
      ColdpTerm.ordinal,

      ColdpTerm.class_,
      ColdpTerm.subclass,
      ColdpTerm.order,
      ColdpTerm.suborder,
      ColdpTerm.superfamily,
      ColdpTerm.family,
      ColdpTerm.subfamily,
      ColdpTerm.tribe,
      ColdpTerm.genus,
      ColdpTerm.subgenus,

      ColdpTerm.specificEpithet,
      ColdpTerm.basionymAuthorship,
      ColdpTerm.basionymAuthorshipYear,
      ColdpTerm.combinationAuthorship,
      ColdpTerm.combinationAuthorshipYear,
      ColdpTerm.nameReferenceID,

      ColdpTerm.extinct,
      ColdpTerm.link,
      ColdpTerm.remarks
    ));
    refWriter = additionalWriter(ColdpTerm.Reference, List.of(
        ColdpTerm.ID,
        ColdpTerm.citation,
        ColdpTerm.link
    ));
    var vWriter = additionalWriter(ColdpTerm.VernacularName, List.of(
        ColdpTerm.taxonID,
        ColdpTerm.language,
        ColdpTerm.name
    ));
    var dWriter = additionalWriter(ColdpTerm.Distribution, List.of(
        ColdpTerm.taxonID,
        ColdpTerm.gazetteer,
        ColdpTerm.area,
        ColdpTerm.areaID
    ));
    // Vouchers can be repeated descriptions, e.g. "lost (number not known)".
    // Keep the citation but let the importer assign the optional specimen ID.
    var typeColumns = List.of(
        ColdpTerm.nameID,
        ColdpTerm.status,
        ColdpTerm.citation,
        ColdpTerm.locality,
        ColdpTerm.latitude,
        ColdpTerm.longitude,
        ColdpTerm.link
    );

    // create incertae_sedis record to hold unknown ones
    final String incertaeSedisID = "incertae_sedis";
    writer.set(ColdpTerm.ID, incertaeSedisID);
    writer.set(ColdpTerm.rank, "unranked");
    writer.set(ColdpTerm.scientificName, "incertae sedis");
    writer.set(ColdpTerm.status, TaxonomicStatus.PROVISIONALLY_ACCEPTED);
    writer.next();

    // Some localities start with an unmatched quote. Use CSV to escape it
    // explicitly, so quote detection cannot absorb subsequent records.
    try (var in = UTF8IoUtils.readerFromFile(fSpecies);
         var tWriter = new TermWriter(CsvWriter.fromFile(new File(dir, "TypeMaterial.csv")),
             ColdpTerm.TypeMaterial, typeColumns)) {
      for (var row : dataParser().iterateRecords(in)) {
        final var taxonID = clean(row.getString("id"));
        final var sciname = clean(row.getString("sciName").replaceAll("_", " "));
        writer.set(ColdpTerm.ID, taxonID);
        writer.set(ColdpTerm.rank, "species");
        writer.set(ColdpTerm.scientificName, sciname);
        writer.set(ColdpTerm.ordinal, clean(row.getString("phylosort")));
        // flat classification - not all exist as coldp terms
        writer.set(ColdpTerm.class_, "Mammalia");
        writer.set(ColdpTerm.subclass, clean(row.getString("subclass")));
        writer.set(ColdpTerm.order, clean(row.getString("order")));
        writer.set(ColdpTerm.suborder, clean(row.getString("suborder")));
        writer.set(ColdpTerm.superfamily, clean(row.getString("superfamily")));
        writer.set(ColdpTerm.family, clean(row.getString("family")));
        writer.set(ColdpTerm.subfamily, clean(row.getString("subfamily")));
        writer.set(ColdpTerm.tribe, clean(row.getString("tribe")));
        writer.set(ColdpTerm.genus, clean(row.getString("genus")));
        writer.set(ColdpTerm.subgenus, clean(row.getString("subgenus")));

        writer.set(ColdpTerm.specificEpithet, clean(row.getString("specificEpithet")));

        writeAuthorship(bool(row.getString("authorityParentheses")),
            clean(row.getString("authoritySpeciesAuthor")), clean(row.getString("authoritySpeciesYear")));

        var citation = clean(row.getString("authoritySpeciesCitation"));
        if (citation != null) {
          writer.set(ColdpTerm.nameReferenceID, refCache.get(citation));
        }

        writer.set(ColdpTerm.link, clean(row.getString("authoritySpeciesLink")));

        var voucher = clean(row.getString("typeVoucher"));
        if (voucher != null) {
          tWriter.set(ColdpTerm.nameID, taxonID);
          tWriter.set(ColdpTerm.citation, voucher);
          tWriter.set(ColdpTerm.status, clean(row.getString("typeKind")));
          tWriter.set(ColdpTerm.link, clean(row.getString("typeVoucherURIs")));
          tWriter.set(ColdpTerm.locality, clean(row.getString("typeLocality")));
          tWriter.set(ColdpTerm.latitude, clean(row.getString("typeLocalityLatitude")));
          tWriter.set(ColdpTerm.longitude, clean(row.getString("typeLocalityLongitude")));
          tWriter.next();
        }
        writer.set(ColdpTerm.extinct, bool(row.getString("extinct")));
        writer.set(ColdpTerm.remarks, clean(row.getString("taxonomyNotes")));
        writer.next();

        // DISTRIBUTION
        var realms = clean(row.getString("biogeographicRealm"));
        if (realms != null) {
          for (var r : realms.split("\\|")) {
            dWriter.set(ColdpTerm.taxonID, taxonID);
            dWriter.set(ColdpTerm.gazetteer, "realm");
            dWriter.set(ColdpTerm.area, r);
            dWriter.next();
          }
        }
        var countries = clean(row.getString("countryDistribution"));
        if (countries != null) {
          for (var c : countries.split("\\|")) {
            dWriter.set(ColdpTerm.taxonID, taxonID);
            dWriter.set(ColdpTerm.gazetteer, Gazetteer.ISO);
            dWriter.set(ColdpTerm.area, c);
            dWriter.next();
          }
        }
        var dnotes = clean(row.getString("distributionNotes"));
        if (dnotes != null) {
          dWriter.set(ColdpTerm.taxonID, taxonID);
          dWriter.set(ColdpTerm.gazetteer, Gazetteer.TEXT);
          dWriter.set(ColdpTerm.area, dnotes);
          dWriter.next();
        }

        // Subspecies are annotated prose and cannot be split into accepted epithets.

        // VERNACULARS
        List<String> verns = new ArrayList<>();
        verns.add(clean(row.getString("mainCommonName")));
        var addVerns = clean(row.getString("otherCommonNames"));
        if (addVerns != null) {
          verns.addAll(Arrays.stream(addVerns.split("\\|")).toList());
        }
        if (!verns.isEmpty()) {
          for (String vn : verns) {
            vWriter.set(ColdpTerm.taxonID, taxonID);
            vWriter.set(ColdpTerm.name, vn);
            vWriter.set(ColdpTerm.language, "eng");
            vWriter.next();
          }
        }
      }
    }

    // SYNONYM FILE
    try (var in = UTF8IoUtils.readerFromFile(fSyn)) {
      var iter = dataParser().iterateRecords(in).iterator();
      while (iter.hasNext()) {
        var row = synonym(iter.next());
        var line = iter.getContext().currentLine();
        var status = row.status();
        if (status != null && status.equalsIgnoreCase("species")) {
          // Already included from the species table.
          continue;
        }
        var synRank = row.rank();
        if (synRank != null && (
                synRank.equalsIgnoreCase("synonym_species") ||
                synRank.equalsIgnoreCase("informal_species")
        )) {
          LOG.warn("Ignore {} entry in synonyms file: {}", synRank, line);
          continue;
        }

        writer.set(ColdpTerm.ID, row.id());
        writer.set(ColdpTerm.parentID, ObjectUtils.coalesce(row.speciesId(), incertaeSedisID));
        writeAuthorship(row.parentheses(), row.author(), row.year());
        writer.set(ColdpTerm.nameStatus, row.nameStatus());
        writer.set(ColdpTerm.status, status);

        writer.set(ColdpTerm.scientificName, row.scientificName());
        writer.set(ColdpTerm.rank, synRank);

        var citation = row.citation();
        if (citation != null) {
          writer.set(ColdpTerm.nameReferenceID, refCache.get(citation));
        }
        writer.set(ColdpTerm.remarks, row.comments());

        writer.next();
      }
    }
  }

  record Synonym(String id, String speciesId, String status, String nameStatus, String rank,
                 String scientificName, boolean parentheses, String author, String year,
                 String citation, String comments) {}

  // Both MDD tables gain columns between releases. Use their headers to avoid
  // silently shifting fields, especially the accepted species ID.
  static CsvParser dataParser() {
    // Name usage lists can reach 30,000 characters.
    return CsvUtils.newCsvParser(65536, true);
  }

  static Synonym synonym(Record row) {
    var status = clean(row.getString("MDD_validity"));
    // These are distinct in MDD but share a ColDP taxonomic status.
    // Keep the more precise nomenclatural status in nameStatus.
    if (status != null) {
      status = switch (status.toLowerCase(Locale.ROOT)) {
        case "name_combination", "variant_spelling", "misspelling", "reranking" -> "synonym";
        default -> status;
      };
    }
    return new Synonym(clean(row.getString("MDD_syn_ID")), clean(row.getString("MDD_species_id")), status,
        clean(row.getString("MDD_nomenclature_status")), clean(row.getString("MDD_original_rank")),
        name(row.getString("MDD_original_combination")), bool(row.getString("MDD_authority_parentheses")),
        clean(row.getString("MDD_author")), clean(row.getString("MDD_year")), clean(row.getString("MDD_authority_citation")),
        clean(row.getString("MDD_comments")));
  }

  private void writeAuthorship(boolean parenthis, String author, String year) {
    if (parenthis) {
      writer.set(ColdpTerm.basionymAuthorship, author);
      writer.set(ColdpTerm.basionymAuthorshipYear, year);
    } else {
      writer.set(ColdpTerm.combinationAuthorship, author);
      writer.set(ColdpTerm.combinationAuthorshipYear, year);
    }
  }
  static String name(String x) {
    x = clean(x);
    if (x != null) {
      // Genus epithet subepithet
      StringBuilder sb = new StringBuilder();
      for (String word : x.split("\\s+")) {
        if (sb.length() > 0) {
          sb.append(' ');
          sb.append(word.trim().toLowerCase());
        } else {
          sb.append(StringUtils.capitalize(word.trim().toLowerCase()));
        }
      }
      return sb.toString();
    }
    return null;
  }
  static String clean(String x) {
    return StringUtils.isBlank(x) || x.equals("NA")? null : x.trim();
  }
  static boolean bool(String x) {
    x = clean(x);
    return x != null && x.equals("1");
  }

  @Override
  protected void addMetadata() throws Exception {
    // find version from mdd file
    String version = null;
    Pattern vPattern = Pattern.compile("_v(\\d+\\.\\d+)");
    var m = vPattern.matcher(fSpecies.getName());
    if (m.find()) {
      version = m.group(1);
    }
    metadata.put("version", version);

    // read META
    Date issued = null;
    var csv = CsvUtils.newCsvParser(24000);
    try (var in = UTF8IoUtils.readerFromFile(fMeta)) {
      IterableResult<String[], ParsingContext> it = csv.iterate(in);
      for (var row : it) {
        if (row[0] != null) {
          if (row[0].equals("Tabs")) {
            // Recent versions provide the date in release.toml instead.
            break;
          } else {
            var format = new SimpleDateFormat("dd-MMMM-yy", Locale.ENGLISH);
            issued = format.parse(row[0]);
            break;
          }
        }
      }
    }

    if (issued != null) {
      metadata.put("issued", new SimpleDateFormat("yyyy-MM-dd").format(issued));
    } else {
      var release = fMeta.toPath().resolveSibling("release.toml");
      if (Files.exists(release)) {
        var date = releaseDate(Files.readString(release));
        if (date != null) metadata.put("issued", date);
      }
    }

    addSource(new DOI("https://doi.org/10.1101/2025.02.27.640393"));
    addSource(new DOI("https://doi.org/10.1093/jmammal/gyx147"));
    super.addMetadata();
  }

  static String releaseDate(String toml) {
    var date = Pattern.compile("(?m)^\\h*release_date\\h*=\\h*[\"']?(\\d{4}-\\d{2}-\\d{2})").matcher(toml);
    return date.find() ? LocalDate.parse(date.group(1)).toString() : null;
  }

}
