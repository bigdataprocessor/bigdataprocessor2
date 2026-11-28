/*-
 * #%L
 * Fiji plugin for inspection and processing of big image data
 * %%
 * Copyright (C) 2018 - 2025 EMBL
 * %%
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 * 
 * 1. Redistributions of source code must retain the above copyright notice,
 *    this list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 * 
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 * #L%
 */
package de.embl.cba.bdp2.save.omezarr;

import com.google.gson.GsonBuilder;
import de.embl.cba.bdp2.image.Image;
import de.embl.cba.bdp2.log.Logger;
import de.embl.cba.bdp2.log.progress.Progress;
import de.embl.cba.bdp2.open.fileseries.FileInfos;
import de.embl.cba.bdp2.save.AbstractImageSaver;
import de.embl.cba.bdp2.save.SavingSettings;
import de.embl.cba.bdp2.utils.RAISlicer;
import de.embl.cba.bdp2.utils.Utils;
import net.imglib2.RandomAccess;
import net.imglib2.RandomAccessibleInterval;
import net.imglib2.type.NativeType;
import net.imglib2.type.numeric.RealType;
import net.imglib2.type.numeric.integer.ByteType;
import net.imglib2.type.numeric.integer.IntType;
import net.imglib2.type.numeric.integer.LongType;
import net.imglib2.type.numeric.integer.ShortType;
import net.imglib2.type.numeric.integer.UnsignedByteType;
import net.imglib2.type.numeric.integer.UnsignedIntType;
import net.imglib2.type.numeric.integer.UnsignedLongType;
import net.imglib2.type.numeric.integer.UnsignedShortType;
import net.imglib2.type.numeric.real.DoubleType;
import net.imglib2.type.numeric.real.FloatType;
import org.janelia.saalfeldlab.n5.ByteArrayDataBlock;
import org.janelia.saalfeldlab.n5.Compression;
import org.janelia.saalfeldlab.n5.DataBlock;
import org.janelia.saalfeldlab.n5.DataType;
import org.janelia.saalfeldlab.n5.DatasetAttributes;
import org.janelia.saalfeldlab.n5.DoubleArrayDataBlock;
import org.janelia.saalfeldlab.n5.FileSystemKeyValueAccess;
import org.janelia.saalfeldlab.n5.FloatArrayDataBlock;
import org.janelia.saalfeldlab.n5.GzipCompression;
import org.janelia.saalfeldlab.n5.IntArrayDataBlock;
import org.janelia.saalfeldlab.n5.LongArrayDataBlock;
import org.janelia.saalfeldlab.n5.RawCompression;
import org.janelia.saalfeldlab.n5.ShortArrayDataBlock;
import org.janelia.saalfeldlab.n5.zarr.v3.ZarrV3DatasetAttributes;
import org.janelia.saalfeldlab.n5.zarr.v3.ZarrV3KeyValueWriter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static de.embl.cba.bdp2.utils.DimensionOrder.C;
import static de.embl.cba.bdp2.utils.DimensionOrder.T;
import static de.embl.cba.bdp2.utils.DimensionOrder.X;
import static de.embl.cba.bdp2.utils.DimensionOrder.Y;
import static de.embl.cba.bdp2.utils.DimensionOrder.Z;

public class OMEZarrImageSaver< R extends RealType< R > & NativeType< R > > extends AbstractImageSaver
{
    private static final String SCALE_PATH = "0";
    private static final double TARGET_CHUNK_BYTES = 5.0 * 1024.0 * 1024.0;
    private static final double TARGET_SHARD_BYTES = 1024.0 * 1024.0 * 1024.0;

    private final Image< R > image;
    private final SavingSettings savingSettings;
    private final ExecutorService executorService;
    private final AtomicBoolean stop;

    public OMEZarrImageSaver(
            final Image< R > image,
            final SavingSettings savingSettings,
            final ExecutorService executorService )
    {
        this.image = image;
        this.savingSettings = savingSettings;
        this.executorService = executorService;
        this.stop = new AtomicBoolean( false );
    }

    @Override
    public void startSave()
    {
        final String outputPath = getOmeZarrPath( savingSettings.volumesFilePathStump );
        final long[] imageDimensions = image.getDimensionsXYZCT();
        final int tStart = Math.max( savingSettings.tStart, 0 );
        final int tEnd = ( int ) Math.min( savingSettings.tEnd, imageDimensions[ T ] - 1 );

        if ( tEnd < tStart )
            throw new IllegalArgumentException( "Invalid time range: tEnd < tStart." );

        final int tCount = tEnd - tStart + 1;
        final long cSize = imageDimensions[ C ];
        final long zSize = imageDimensions[ Z ];
        final long ySize = imageDimensions[ Y ];
        final long xSize = imageDimensions[ X ];
        final long[] datasetDimensions = new long[]{ tCount, cSize, zSize, ySize, xSize };
        final DataType dataType = getDataType( image.getType() );
        final Compression compression = getCompression( savingSettings.compression );
        final int bytesPerElement = getBytesPerElement( dataType );
        final int[] chunkSizeZYX = getChunkSizeZYX( zSize, ySize, xSize, bytesPerElement );
        final int[] shardSizeZYX = getShardSizeZYX( zSize, ySize, xSize, chunkSizeZYX, bytesPerElement );
        final int[] innerChunkTCZYX = new int[]{ 1, 1, chunkSizeZYX[ 0 ], chunkSizeZYX[ 1 ], chunkSizeZYX[ 2 ] };
        final int[] shardTCZYX = new int[]{ 1, 1, shardSizeZYX[ 0 ], shardSizeZYX[ 1 ], shardSizeZYX[ 2 ] };
        final String[] dimensionNames = new String[]{ "t", "c", "z", "y", "x" };

        Logger.info( "Saving OME-Zarr v0.5 (Zarr v3) to: " + outputPath );
        Logger.info( "OME-Zarr chunk size (internal TCZYX): " + java.util.Arrays.toString( innerChunkTCZYX ) );
        Logger.info( "OME-Zarr shard size (internal TCZYX): " + java.util.Arrays.toString( shardTCZYX ) );

        final ZarrV3KeyValueWriter setupWriter = createWriter( outputPath );
        final ZarrV3DatasetAttributes datasetAttributes = ZarrV3DatasetAttributes.builder( datasetDimensions, dataType )
                .dimensionNames( dimensionNames )
                .blockSize( shardTCZYX )
                .chunkSize( innerChunkTCZYX )
                .compression( compression )
                .build();

        setupWriter.createGroup( "/" );
        setupWriter.createDataset( SCALE_PATH, datasetAttributes );
        setupWriter.setAttribute( "/", "multiscales", createMultiscalesMetadata( image ) );
        setupWriter.setAttribute( "/", "omero", createOmeroMetadata() );

        final List< Future > futures = new ArrayList<>();
        for ( int tLocal = 0; tLocal < tCount; tLocal++ )
        {
            final int timepoint = tStart + tLocal;
            final int tLocalFinal = tLocal;
            futures.add( executorService.submit( () -> saveTimepoint( outputPath, dataType, innerChunkTCZYX, timepoint, tLocalFinal ) ) );
        }

        final Thread progressThread = new Thread(
                () -> Progress.informProgressListeners(
                        futures,
                        FileInfos.PROGRESS_UPDATE_MILLISECONDS,
                        progressListeners ) );

        progressThread.start();
    }

    @Override
    public void stopSave()
    {
        stop.set( true );
        Utils.shutdownThreadPack( executorService, TIME_OUT_SECONDS );
    }

    private void saveTimepoint(
            final String outputPath,
            final DataType dataType,
            final int[] innerChunkTCZYX,
            final int timepoint,
            final int tLocal )
    {
        if ( stop.get() )
            return;

        final ZarrV3KeyValueWriter writer = createWriter( outputPath );
        final DatasetAttributes attributes = writer.getDatasetAttributes( SCALE_PATH );
        final long cSize = image.getDimensionsXYZCT()[ C ];
        final int chunkZ = innerChunkTCZYX[ 2 ];
        final int chunkY = innerChunkTCZYX[ 3 ];
        final int chunkX = innerChunkTCZYX[ 4 ];

        for ( int c = 0; c < cSize; c++ )
        {
            if ( stop.get() )
                return;

            final RandomAccessibleInterval< R > volume = RAISlicer.createVolumeCopy(
                    image.getRai(),
                    c,
                    timepoint,
                    savingSettings.numProcessingThreads,
                    image.getType() );

            final long zSize = volume.dimension( 2 );
            final long ySize = volume.dimension( 1 );
            final long xSize = volume.dimension( 0 );
            final int zBlocks = ( int ) Math.ceil( ( double ) zSize / chunkZ );
            final int yBlocks = ( int ) Math.ceil( ( double ) ySize / chunkY );
            final int xBlocks = ( int ) Math.ceil( ( double ) xSize / chunkX );

            for ( int gz = 0; gz < zBlocks; gz++ )
            {
                final int zStart = gz * chunkZ;
                final int zLength = ( int ) Math.min( chunkZ, zSize - zStart );

                for ( int gy = 0; gy < yBlocks; gy++ )
                {
                    final int yStart = gy * chunkY;
                    final int yLength = ( int ) Math.min( chunkY, ySize - yStart );

                    for ( int gx = 0; gx < xBlocks; gx++ )
                    {
                        if ( stop.get() )
                            return;

                        final int xStart = gx * chunkX;
                        final int xLength = ( int ) Math.min( chunkX, xSize - xStart );
                        final int[] actualBlockSize = new int[]{ 1, 1, chunkZ, chunkY, chunkX };
                        final long[] blockGridPosition = new long[]{ tLocal, c, gz, gy, gx };
                        final DataBlock< ? > dataBlock = createDataBlock(
                                volume,
                                dataType,
                                xStart,
                                yStart,
                                zStart,
                                chunkX,
                                chunkY,
                                chunkZ,
                                xLength,
                                yLength,
                                zLength,
                                actualBlockSize,
                                blockGridPosition );

                        writer.writeChunk( SCALE_PATH, attributes, dataBlock );
                    }
                }
            }
        }
    }

    private ZarrV3KeyValueWriter createWriter( final String outputPath )
    {
        return new ZarrV3KeyValueWriter(
                new FileSystemKeyValueAccess(),
                outputPath,
                new GsonBuilder(),
                true );
    }

    private DataBlock< ? > createDataBlock(
            final RandomAccessibleInterval< R > volume,
            final DataType dataType,
            final int xStart,
            final int yStart,
            final int zStart,
            final int xLength,
            final int yLength,
            final int zLength,
            final int validXLength,
            final int validYLength,
            final int validZLength,
            final int[] blockSize,
            final long[] gridPosition )
    {
        final int numElements = zLength * yLength * xLength;
        final RandomAccess< R > randomAccess = volume.randomAccess();

        switch ( dataType )
        {
            case UINT8:
            case INT8:
            {
                final byte[] data = new byte[ numElements ];
                fillByteData( randomAccess, data, xStart, yStart, zStart, xLength, yLength, zLength, validXLength, validYLength, validZLength );
                return new ByteArrayDataBlock( blockSize, gridPosition, data );
            }
            case UINT16:
            case INT16:
            {
                final short[] data = new short[ numElements ];
                fillShortData( randomAccess, data, xStart, yStart, zStart, xLength, yLength, zLength, validXLength, validYLength, validZLength );
                return new ShortArrayDataBlock( blockSize, gridPosition, data );
            }
            case UINT32:
            case INT32:
            {
                final int[] data = new int[ numElements ];
                fillIntData( randomAccess, data, xStart, yStart, zStart, xLength, yLength, zLength, validXLength, validYLength, validZLength );
                return new IntArrayDataBlock( blockSize, gridPosition, data );
            }
            case UINT64:
            case INT64:
            {
                final long[] data = new long[ numElements ];
                fillLongData( randomAccess, data, xStart, yStart, zStart, xLength, yLength, zLength, validXLength, validYLength, validZLength );
                return new LongArrayDataBlock( blockSize, gridPosition, data );
            }
            case FLOAT32:
            {
                final float[] data = new float[ numElements ];
                fillFloatData( randomAccess, data, xStart, yStart, zStart, xLength, yLength, zLength, validXLength, validYLength, validZLength );
                return new FloatArrayDataBlock( blockSize, gridPosition, data );
            }
            case FLOAT64:
            {
                final double[] data = new double[ numElements ];
                fillDoubleData( randomAccess, data, xStart, yStart, zStart, xLength, yLength, zLength, validXLength, validYLength, validZLength );
                return new DoubleArrayDataBlock( blockSize, gridPosition, data );
            }
            default:
                throw new UnsupportedOperationException( "Unsupported OME-Zarr data type: " + dataType );
        }
    }

    private void fillByteData(
            final RandomAccess< R > randomAccess,
            final byte[] data,
            final int xStart,
            final int yStart,
            final int zStart,
            final int xLength,
            final int yLength,
            final int zLength,
            final int validXLength,
            final int validYLength,
            final int validZLength )
    {
        int i = 0;
        for ( int x = 0; x < xLength; x++ )
            for ( int y = 0; y < yLength; y++ )
                for ( int z = 0; z < zLength; z++ )
                {
                    if ( x < validXLength && y < validYLength && z < validZLength )
                    {
                        randomAccess.setPosition( xStart + x, 0 );
                        randomAccess.setPosition( yStart + y, 1 );
                        randomAccess.setPosition( zStart + z, 2 );
                        data[ i++ ] = ( byte ) Math.round( randomAccess.get().getRealDouble() );
                    }
                    else
                    {
                        data[ i++ ] = 0;
                    }
                }
    }

    private void fillShortData(
            final RandomAccess< R > randomAccess,
            final short[] data,
            final int xStart,
            final int yStart,
            final int zStart,
            final int xLength,
            final int yLength,
            final int zLength,
            final int validXLength,
            final int validYLength,
            final int validZLength )
    {
        int i = 0;
        for ( int x = 0; x < xLength; x++ )
            for ( int y = 0; y < yLength; y++ )
                for ( int z = 0; z < zLength; z++ )
                {
                    if ( x < validXLength && y < validYLength && z < validZLength )
                    {
                        randomAccess.setPosition( xStart + x, 0 );
                        randomAccess.setPosition( yStart + y, 1 );
                        randomAccess.setPosition( zStart + z, 2 );
                        data[ i++ ] = ( short ) Math.round( randomAccess.get().getRealDouble() );
                    }
                    else
                    {
                        data[ i++ ] = 0;
                    }
                }
    }

    private void fillIntData(
            final RandomAccess< R > randomAccess,
            final int[] data,
            final int xStart,
            final int yStart,
            final int zStart,
            final int xLength,
            final int yLength,
            final int zLength,
            final int validXLength,
            final int validYLength,
            final int validZLength )
    {
        int i = 0;
        for ( int x = 0; x < xLength; x++ )
            for ( int y = 0; y < yLength; y++ )
                for ( int z = 0; z < zLength; z++ )
                {
                    if ( x < validXLength && y < validYLength && z < validZLength )
                    {
                        randomAccess.setPosition( xStart + x, 0 );
                        randomAccess.setPosition( yStart + y, 1 );
                        randomAccess.setPosition( zStart + z, 2 );
                        data[ i++ ] = ( int ) Math.round( randomAccess.get().getRealDouble() );
                    }
                    else
                    {
                        data[ i++ ] = 0;
                    }
                }
    }

    private void fillLongData(
            final RandomAccess< R > randomAccess,
            final long[] data,
            final int xStart,
            final int yStart,
            final int zStart,
            final int xLength,
            final int yLength,
            final int zLength,
            final int validXLength,
            final int validYLength,
            final int validZLength )
    {
        int i = 0;
        for ( int x = 0; x < xLength; x++ )
            for ( int y = 0; y < yLength; y++ )
                for ( int z = 0; z < zLength; z++ )
                {
                    if ( x < validXLength && y < validYLength && z < validZLength )
                    {
                        randomAccess.setPosition( xStart + x, 0 );
                        randomAccess.setPosition( yStart + y, 1 );
                        randomAccess.setPosition( zStart + z, 2 );
                        data[ i++ ] = Math.round( randomAccess.get().getRealDouble() );
                    }
                    else
                    {
                        data[ i++ ] = 0;
                    }
                }
    }

    private void fillFloatData(
            final RandomAccess< R > randomAccess,
            final float[] data,
            final int xStart,
            final int yStart,
            final int zStart,
            final int xLength,
            final int yLength,
            final int zLength,
            final int validXLength,
            final int validYLength,
            final int validZLength )
    {
        int i = 0;
        for ( int x = 0; x < xLength; x++ )
            for ( int y = 0; y < yLength; y++ )
                for ( int z = 0; z < zLength; z++ )
                {
                    if ( x < validXLength && y < validYLength && z < validZLength )
                    {
                        randomAccess.setPosition( xStart + x, 0 );
                        randomAccess.setPosition( yStart + y, 1 );
                        randomAccess.setPosition( zStart + z, 2 );
                        data[ i++ ] = randomAccess.get().getRealFloat();
                    }
                    else
                    {
                        data[ i++ ] = 0;
                    }
                }
    }

    private void fillDoubleData(
            final RandomAccess< R > randomAccess,
            final double[] data,
            final int xStart,
            final int yStart,
            final int zStart,
            final int xLength,
            final int yLength,
            final int zLength,
            final int validXLength,
            final int validYLength,
            final int validZLength )
    {
        int i = 0;
        for ( int x = 0; x < xLength; x++ )
            for ( int y = 0; y < yLength; y++ )
                for ( int z = 0; z < zLength; z++ )
                {
                    if ( x < validXLength && y < validYLength && z < validZLength )
                    {
                        randomAccess.setPosition( xStart + x, 0 );
                        randomAccess.setPosition( yStart + y, 1 );
                        randomAccess.setPosition( zStart + z, 2 );
                        data[ i++ ] = randomAccess.get().getRealDouble();
                    }
                    else
                    {
                        data[ i++ ] = 0;
                    }
                }
    }

    private int[] getChunkSizeZYX( final long zSize, final long ySize, final long xSize, final int bytesPerElement )
    {
        int chunkZ = 1;
        int chunkY = ( int ) Math.max( 1, Math.min( ySize, 128 ) );
        int chunkX = ( int ) Math.max( 1, Math.min( xSize, 128 ) );

        while ( true )
        {
            final double currentBytes = ( double ) chunkZ * chunkY * chunkX * bytesPerElement;
            if ( currentBytes >= TARGET_CHUNK_BYTES )
                break;

            boolean grew = false;
            if ( chunkX <= chunkY && chunkX < xSize )
            {
                final int next = ( int ) Math.min( xSize, chunkX * 2L );
                if ( next > chunkX )
                {
                    chunkX = next;
                    grew = true;
                }
            }
            else if ( chunkY <= chunkZ && chunkY < ySize )
            {
                final int next = ( int ) Math.min( ySize, chunkY * 2L );
                if ( next > chunkY )
                {
                    chunkY = next;
                    grew = true;
                }
            }
            else if ( chunkZ < zSize )
            {
                final int next = ( int ) Math.min( zSize, chunkZ * 2L );
                if ( next > chunkZ )
                {
                    chunkZ = next;
                    grew = true;
                }
            }
            else
            {
                break;
            }

            if ( ! grew )
                break;
        }

        return new int[]{ chunkZ, chunkY, chunkX };
    }

    private int[] getShardSizeZYX(
            final long zSize,
            final long ySize,
            final long xSize,
            final int[] chunkSizeZYX,
            final int bytesPerElement )
    {
        final double chunkBytes = ( double ) chunkSizeZYX[ 0 ] * chunkSizeZYX[ 1 ] * chunkSizeZYX[ 2 ] * bytesPerElement;
        final int targetChunksPerShard = ( int ) Math.max( 1, Math.ceil( TARGET_SHARD_BYTES / chunkBytes ) );
        final int maxFactorZ = Math.max( 1, ( int ) Math.ceil( ( double ) zSize / chunkSizeZYX[ 0 ] ) );
        final int maxFactorY = Math.max( 1, ( int ) Math.ceil( ( double ) ySize / chunkSizeZYX[ 1 ] ) );
        final int maxFactorX = Math.max( 1, ( int ) Math.ceil( ( double ) xSize / chunkSizeZYX[ 2 ] ) );

        int factorZ = 1;
        int factorY = 1;
        int factorX = 1;

        while ( ( factorZ * factorY * factorX ) < targetChunksPerShard )
        {
            if ( factorX <= factorY && factorX <= factorZ && factorX < maxFactorX )
                factorX++;
            else if ( factorY <= factorZ && factorY < maxFactorY )
                factorY++;
            else if ( factorZ < maxFactorZ )
                factorZ++;
            else
                break;
        }

        return new int[]{
                chunkSizeZYX[ 0 ] * factorZ,
                chunkSizeZYX[ 1 ] * factorY,
                chunkSizeZYX[ 2 ] * factorX
        };
    }

    private Compression getCompression( final String compression )
    {
        if ( SavingSettings.COMPRESSION_NONE.equals( compression ) )
            return new RawCompression();
        return new GzipCompression();
    }

    private int getBytesPerElement( final DataType dataType )
    {
        switch ( dataType )
        {
            case UINT8:
            case INT8:
                return 1;
            case UINT16:
            case INT16:
                return 2;
            case UINT32:
            case INT32:
            case FLOAT32:
                return 4;
            case UINT64:
            case INT64:
            case FLOAT64:
                return 8;
            default:
                throw new UnsupportedOperationException( "Unsupported OME-Zarr data type: " + dataType );
        }
    }

    private DataType getDataType( final RealType< ? > type )
    {
        if ( type instanceof UnsignedByteType )
            return DataType.UINT8;
        if ( type instanceof ByteType )
            return DataType.INT8;
        if ( type instanceof UnsignedShortType )
            return DataType.UINT16;
        if ( type instanceof ShortType )
            return DataType.INT16;
        if ( type instanceof UnsignedIntType )
            return DataType.UINT32;
        if ( type instanceof IntType )
            return DataType.INT32;
        if ( type instanceof UnsignedLongType )
            return DataType.UINT64;
        if ( type instanceof LongType )
            return DataType.INT64;
        if ( type instanceof FloatType )
            return DataType.FLOAT32;
        if ( type instanceof DoubleType )
            return DataType.FLOAT64;

        throw new UnsupportedOperationException( "Unsupported OME-Zarr pixel type: " + type.getClass().getSimpleName() );
    }

    private String getOmeZarrPath( final String pathStump )
    {
        if ( pathStump.endsWith( ".ome.zarr" ) || pathStump.endsWith( ".zarr" ) )
            return pathStump;
        return pathStump + ".ome.zarr";
    }

    private List< Map< String, Object > > createMultiscalesMetadata( final Image< R > image )
    {
        final List< Map< String, Object > > multiscales = new ArrayList<>();
        final Map< String, Object > multiscale = new HashMap<>();
        multiscale.put( "version", "0.5" );
        multiscale.put( "name", image.getName() );
        multiscale.put( "axes", createAxesMetadata( image ) );
        multiscale.put( "datasets", createDatasetMetadata( image ) );
        multiscales.add( multiscale );
        return multiscales;
    }

    private List< Map< String, Object > > createAxesMetadata( final Image< R > image )
    {
        final String spatialUnit = image.getVoxelUnit().getSymbol();

        final List< Map< String, Object > > axes = new ArrayList<>();
        axes.add( createAxis( "x", "space", spatialUnit ) );
        axes.add( createAxis( "y", "space", spatialUnit ) );
        axes.add( createAxis( "z", "space", spatialUnit ) );
        axes.add( createAxis( "c", "channel", null ) );
        axes.add( createAxis( "t", "time", "frame" ) );
        return axes;
    }

    private List< Map< String, Object > > createDatasetMetadata( final Image< R > image )
    {
        final List< Map< String, Object > > datasets = new ArrayList<>();
        final Map< String, Object > dataset = new HashMap<>();
        final Map< String, Object > transform = new HashMap<>();
        final List< Map< String, Object > > transformations = new ArrayList<>();
        final double[] voxelDimensions = image.getVoxelDimensions();

        transform.put( "type", "scale" );
        transform.put( "scale", new double[]{ voxelDimensions[ 0 ], voxelDimensions[ 1 ], voxelDimensions[ 2 ], 1.0, 1.0 } );
        transformations.add( transform );
        dataset.put( "path", SCALE_PATH );
        dataset.put( "coordinateTransformations", transformations );
        datasets.add( dataset );

        return datasets;
    }

    private Map< String, Object > createAxis( final String name, final String type, final String unit )
    {
        final Map< String, Object > axis = new HashMap<>();
        axis.put( "name", name );
        axis.put( "type", type );

        if ( unit != null )
            axis.put( "unit", unit );

        return axis;
    }

    private Map< String, Object > createOmeroMetadata()
    {
        final Map< String, Object > omero = new HashMap<>();
        final List< Map< String, Object > > channels = new ArrayList<>();
        final int numChannels = image.getChannelNames().length;

        for ( int c = 0; c < numChannels; c++ )
        {
            final Map< String, Object > channel = new HashMap<>();
            channel.put( "label", SavingSettings.getChannelName( c, savingSettings, image ) );
            channels.add( channel );
        }

        omero.put( "channels", channels );
        return omero;
    }
}
